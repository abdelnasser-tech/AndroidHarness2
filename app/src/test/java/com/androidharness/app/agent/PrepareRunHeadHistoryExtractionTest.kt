package com.androidharness.app.agent

import com.androidharness.app.config.HarnessConfig
import com.androidharness.app.config.HookContext
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.data.AppSettings
import com.androidharness.app.data.ConversationConfig
import com.androidharness.app.data.ConversationKind
import com.androidharness.app.llm.ModelEntry
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderType
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.skills.SkillStore
import com.androidharness.app.workspace.FileFs
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin + behavior tests for the prepareRun head and
 * capability/history extractions: settings snapshot, config/skill
 * freeze, hooks, emitter, blocked-prompt exit and budget/anchor
 * state live in PrepareRunHead; the model-capability gate and
 * history resolve/image strip live in PrepareRunHistory, both
 * behind Host seams carrying the engine's own dependencies.
 * AgentEngine only delegates and re-enters the run context. Prefix
 * settings, budget and working-history bytes are frozen-prefix
 * material, so drift must fail in CI, not re-bill warm chats.
 */
class PrepareRunHeadHistoryExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/agent/$name").readText()

    @Test fun engineDelegatesAndBodiesMovedVerbatim() {
        val engine = source("AgentEngine.kt")
        val head = source("PrepareRunHead.kt")
        val history = source("PrepareRunHistory.kt")

        assertEquals(1, engine.split("PrepareRunHead.prepare(").size - 1)
        assertEquals(1, engine.split("PrepareRunHistory.prepare(").size - 1)
        assertTrue(engine.contains(
            "PrepareRunHead.Host(cavemanSettings, ::configuration, skills, pluginHooks,"))
        assertTrue(engine.contains("learnedCharsPerToken)"))
        assertTrue(engine.contains("return withContext(head.runContext) {"))
        assertTrue(engine.contains(
            "PrepareRunHistory.Host(imageStore::resolve, imageStore::remoteImage,"))
        assertTrue(engine.contains("{ it.withImagesResolved() }, ::stripImagesWithVisionFallback)"))
        assertTrue(engine.contains("projectConfig, head.emit) ?: return@withContext null"))
        assertTrue(engine.contains("earlyNotices, head.hook,"))
        assertTrue(engine.contains("hooksActive, startNotes, head.emit,"))

        // Moved bodies are gone from prepareRun (the run loop keeps its
        // own hook shim and image-rejection strip call site).
        assertFalse(engine.contains("SessionStartHookCache.key("))
        assertFalse(engine.contains("Prompt blocked by a plugin hook"))
        assertFalse(engine.contains("is a \${capabilities.modelType.label.lowercase()} model"))
        assertFalse(engine.contains("ChatImageTurnInventory(working)"))

        val headLiterals = listOf(
            "val runSettings = host.cavemanSettings()",
            ".hidingDisabledSkills(runSettings.disabledSkills)",
            "pluginSummaries = loadedConfig.pluginSummaries.map {",
            "host.skills.forWorkspace(workspace).configured(projectConfig).freeze()",
            "hookRun = host.hookContext(sessionId, workspace, permissionMode(), mode, projectConfig, config, apiKey, options)",
            "return withContext(runContext) {",
            "runContext.fire(name, event).also { earlyNotices += it.messages }",
            "val hooksActive = projectConfig.plugins.isNotEmpty() && host.pluginHooks != null",
            "plugin.name + \":\" + plugin.commands.size + \":\" + plugin.hooks.sorted().joinToString(\"+\")",
            "\"hook event=session.start cached, skipped\"",
            "put(\"source\", if (history.any { it.role == Role.ASSISTANT }) \"resume\" else \"startup\")",
            "put(\"message\", runContext.redact(history.lastOrNull { it.role == Role.USER }?.text.orEmpty()))",
            "earlyNotices.forEach { emit(AgentEvent.Notice(it)) }",
            "emit(AgentEvent.Notice(\"Prompt blocked by a plugin hook: \$blockedPrompt\"))",
            "val prefixSettings = PrefixSettings.from(replySettings)",
            "val budget = ContextBudget(ChatContextPolicy.runLimit(conversation.isChat, maxContextTokens,",
            "runCatching { host.learnedCharsPerToken() }.getOrDefault(emptyMap())",
            "CachePrefixLogger.storedAnchor(sessionId,",
            "var roundsSinceCompaction = Int.MAX_VALUE / 2",
        )
        var at = -1
        for (literal in headLiterals) {
            val next = head.indexOf(literal, at + 1)
            assertTrue("missing or out of order: $literal", next > at)
            at = next
        }
        val historyLiterals = listOf(
            "val capabilities = com.androidharness.app.llm.ModelCapabilities.of(config, options.modelCatalogs)",
            "capabilities.modelType != com.androidharness.app.llm.ModelCapabilities.ModelType.UNKNOWN",
            "\"matching media or voice tool if one is configured.\"))",
            "val imageCapable = capabilities.nativeImages",
            "com.androidharness.app.local.LocalChatCodec.plainChatMessages(history)",
            "val resolvedHistory = chatHistory.map { host.withImagesResolved(it) }",
            "ImageWorkspaceNotes.clampThenAnnotate(it, modelSeesImages = imageCapable)",
            "ChatImageContext.attach(resolvedHistory, resolve = host.resolveImage, load = host.loadImage)",
            "val (sanitized, _) = host.stripImagesWithVisionFallback(",
            "val turnImages = com.androidharness.app.tools.ChatImageTurnInventory(working)",
            "var visionAvailable = imageCapable",
        )
        at = -1
        for (literal in historyLiterals) {
            val next = history.indexOf(literal, at + 1)
            assertTrue("missing or out of order: $literal", next > at)
            at = next
        }
    }

    private val config = ProviderConfig(
        "meta", "Meta", ProviderType.OPENAI_COMPAT,
        "https://api.meta.ai/v1", "muse-ember-1.1",
    )

    private fun headHost(
        settings: AppSettings,
        dir: File,
        configurationReads: () -> Unit = {},
    ): PrepareRunHead.Host = PrepareRunHead.Host(
        cavemanSettings = { settings },
        configuration = { configurationReads(); HarnessConfig() },
        skills = SkillStore(emptyMap(), dir, { null }, { emptySet() }),
        pluginHooks = null,
        hookContext = { sessionId, _, permission, _, _, _, _, _ ->
            HookContext(sessionId = sessionId, permissionMode = permission.name)
        },
        learnedCharsPerToken = { mapOf("meta|muse-ember-1.1" to 3.5) },
    )

    @Test fun headChatSnapshotBudgetAndEmit() {
        val dir = Files.createTempDirectory("prepare-run-head").toFile()
        val settings = AppSettings()
        var configurationReads = 0
        val sent = mutableListOf<AgentEvent>()
        val durable = mutableListOf<AgentEvent>()
        val head = runBlocking {
            PrepareRunHead.prepare(
                headHost(settings, dir) { configurationReads++ },
                sessionId = "session-1",
                config = config,
                apiKey = "key",
                history = listOf(ChatMessage(Role.USER, "hello")),
                permissionMode = { PermissionMode.CONFIRM_RISKY },
                workspace = FileFs(dir),
                options = RequestOptions(),
                maxContextTokens = 1_048_576,
                mode = AgentMode.ACT,
                conversation = ConversationConfig(kind = ConversationKind.CHAT),
                projectConfiguration = null,
                pluginsApproved = true,
                durableEvent = { durable += it },
                sendEvent = { sent += it },
            )
        }
        assertNotNull(head)
        head!!
        // Chat never reads the project configuration; no plugins, so
        // hooks stay inactive and start notes stay empty.
        assertEquals(0, configurationReads)
        assertFalse(head.hooksActive)
        assertEquals("", head.startNotes)
        assertTrue(head.earlyNotices.isEmpty())
        assertSame(settings, head.replySettings)
        assertEquals(PrefixSettings.from(settings), head.prefixSettings)
        assertFalse(head.localChat)
        assertTrue(head.agentContextEnabled)
        assertTrue(head.budget.limit in 1..1_048_576)
        assertEquals(mapOf("meta|muse-ember-1.1" to 3.5), head.learnedRatios)
        assertEquals(0L, head.pendingRequestChars)
        assertEquals(Int.MAX_VALUE / 2, head.roundsSinceCompaction)
        assertNull(head.successfulKeyId)
        // The emitter prefers the durable sink, exactly as inline.
        runBlocking { head.emit(AgentEvent.Notice("hi")) }
        assertEquals(listOf(AgentEvent.Notice("hi")), durable)
        assertTrue(sent.isEmpty())
    }

    private fun historyHost(
        stripCalls: MutableList<List<ChatMessage>>,
    ): PrepareRunHistory.Host = PrepareRunHistory.Host(
        resolveImage = { null },
        loadImage = { null },
        withImagesResolved = { it },
        stripImagesWithVisionFallback = { messages, _, _, _, _ ->
            stripCalls += messages.toList()
            listOf(ChatMessage(Role.USER, "stripped")) to true
        },
    )

    @Test fun historyGateRefusesNonChatModel() {
        val stripCalls = mutableListOf<List<ChatMessage>>()
        val events = mutableListOf<AgentEvent>()
        val result = runBlocking {
            PrepareRunHistory.prepare(
                historyHost(stripCalls),
                config = config.copy(model = "text-embedding-3"),
                apiKey = "key",
                options = RequestOptions(),
                conversation = ConversationConfig(kind = ConversationKind.CHAT),
                history = listOf(ChatMessage(Role.USER, "hello")),
                localChat = false,
                agentContextEnabled = true,
                projectConfig = HarnessConfig(),
                emit = { events += it },
            )
        }
        assertNull(result)
        assertTrue(stripCalls.isEmpty())
        assertEquals(
            listOf(
                AgentEvent.Notice(
                    "text-embedding-3 is a embedding model, not a normal chat model. " +
                        "AH2 did not send this chat, tools, or images to it. Switch to a chat model, or use the " +
                        "matching media or voice tool if one is configured.",
                ),
                AgentEvent.Finished(),
            ),
            events,
        )
    }

    @Test fun historyTextOnlyStripsAndImageCapableDoesNot() {
        val stripCalls = mutableListOf<List<ChatMessage>>()
        val history = listOf(ChatMessage(Role.USER, "hello"))
        // muse-ember is a known vision family, so with no catalog entry
        // the family hint already makes it image-capable; a text-only
        // run needs the provider catalog to report imageInput = false,
        // which overrides the hint.
        val textOnly = runBlocking {
            PrepareRunHistory.prepare(
                historyHost(stripCalls),
                config = config,
                apiKey = "key",
                options = RequestOptions(
                    modelCatalogs = mapOf(
                        "meta" to listOf(ModelEntry("muse-ember-1.1", imageInput = false)),
                    ),
                ),
                conversation = ConversationConfig(kind = ConversationKind.CHAT),
                history = history,
                localChat = false,
                agentContextEnabled = true,
                projectConfig = HarnessConfig(),
                emit = {},
            )
        }
        assertNotNull(textOnly)
        textOnly!!
        assertFalse(textOnly.imageCapable)
        assertFalse(textOnly.visionAvailable)
        assertEquals(listOf("stripped"), textOnly.working.map { it.text })
        assertEquals(1, stripCalls.size)
        assertEquals(history, stripCalls.single())

        val imageCapable = runBlocking {
            PrepareRunHistory.prepare(
                historyHost(stripCalls),
                config = config,
                apiKey = "key",
                options = RequestOptions(
                    modelCatalogs = mapOf(
                        "meta" to listOf(ModelEntry("muse-ember-1.1", imageInput = true)),
                    ),
                ),
                conversation = ConversationConfig(kind = ConversationKind.CHAT),
                history = history,
                localChat = false,
                agentContextEnabled = true,
                projectConfig = HarnessConfig(),
                emit = {},
            )
        }
        assertNotNull(imageCapable)
        imageCapable!!
        assertTrue(imageCapable.imageCapable)
        assertTrue(imageCapable.visionAvailable)
        assertEquals(history, imageCapable.working)
        // No second strip: the catalog says images are native.
        assertEquals(1, stripCalls.size)
    }
}

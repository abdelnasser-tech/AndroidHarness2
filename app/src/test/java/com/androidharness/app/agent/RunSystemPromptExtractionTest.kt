package com.androidharness.app.agent

import com.androidharness.app.caveman.CavemanIntensity
import com.androidharness.app.config.ConfigRunContext
import com.androidharness.app.config.HarnessConfig
import com.androidharness.app.data.ConversationConfig
import com.androidharness.app.data.ConversationKind
import com.androidharness.app.data.ImageFrequency
import com.androidharness.app.data.SearchDepth
import com.androidharness.app.data.WorldBook
import com.androidharness.app.skills.SkillStore
import com.androidharness.app.tools.ToolRegistry
import com.androidharness.app.workspace.ChatWorkspaceBinding
import com.androidharness.app.workspace.ChatWorkspaceFs
import com.androidharness.app.workspace.FileFs
import com.androidharness.app.workspace.WorkspaceFs
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin + byte-equality tests for the runSystemPrompt extraction:
 * bodiesHash field hashing, SystemKeyInputs construction and the
 * FrozenSystemCache getOrBuild frozen build live in RunSystemPrompt
 * behind the Host seam, AgentEngine only delegates with its own frozen
 * cache and constructor values, and every key field / assembly literal
 * moved verbatim. The output is the frozen cache prefix, so a key-field
 * or assembly drift must fail in CI, not silently re-bill every frozen
 * chat prefix.
 */
class RunSystemPromptExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/agent/$name").readText()

    private fun skills(): SkillStore {
        val dir = Files.createTempDirectory("run-system-prompt-test").toFile()
        return SkillStore(emptyMap(), dir, { null }, { emptySet() })
    }

    private fun host(skills: SkillStore): RunSystemPrompt.Host = RunSystemPrompt.Host(
        FrozenSystemCache(null),
        ToolRegistry(emptyList()),
        skills,
        null,
        null,
    )

    private fun prefixSettings(): PrefixSettings = PrefixSettings(
        subagentsEnabled = false,
        storageAccessCards = false,
        deferTools = false,
        componentsOnDemand = false,
        autoContinueQuestions = false,
        cavemanInstalled = false,
        cavemanIntensity = CavemanIntensity.OFF,
        cavemanWenyan = false,
    )

    private suspend fun runPrompt(
        host: RunSystemPrompt.Host,
        skills: SkillStore,
        conversation: ConversationConfig,
        workspace: WorkspaceFs,
        agentContextEnabled: Boolean = true,
        pinnedInstructions: String = "",
        worldBookPlan: WorldBook.Match = WorldBook.Match(),
        sessionId: String = "session",
        repoMapEnabled: Boolean = false,
    ): String {
        val config = HarnessConfig()
        return RunSystemPrompt.runSystemPrompt(
            host, agentContextEnabled, conversation, prefixSettings(),
            pinnedInstructions, skills, config, ConfigRunContext(config, skills),
            repoMapEnabled, workspace, sessionId, SearchDepth.AUTO,
            ImageFrequency.DEFAULT, "", worldBookPlan,
        )
    }

    @Test
    fun engineDelegatesWithOwnMembersAsHost() {
        val engine = source("AgentEngine.kt")
        assertEquals(
            1,
            Regex(
                "RunSystemPrompt\\.Host\\(frozenSystemCache, registry, skills, universalMemory, repoMap\\)",
            ).findAll(engine).count(),
        )
        assertEquals(1, Regex("fun runSystemPrompt\\(").findAll(engine).count())
        // The keying/assembly body no longer lives in the engine.
        assertFalse(engine.contains("bodiesHash"))
        assertFalse(engine.contains("SystemKeyInputs("))
        assertFalse(engine.contains("worldBookSystemHash"))
        assertFalse(engine.contains("Pinned user instructions:"))
    }

    @Test
    fun keyInputsAndAssemblyLiteralsAreVerbatimAndOrdered() {
        val prompt = source("RunSystemPrompt.kt")
        val literals = listOf(
            "if (!agentContextEnabled) return \"\"",
            "val bodiesHash = if (conversation.isChat) \"\" else FrozenSystemCache.sha256(buildString {",
            "fun field(v: String?) { append(v?.length ?: -1).append(':'); if (v != null) append(v); append(';') }",
            "field(PromptBlocks.readWorkspaceDoc(workspace, \"AGENTS.md\") ?: PromptBlocks.readWorkspaceDoc(workspace, \"HARNESS.md\"))",
            "field(PromptBlocks.readWorkspaceDoc(workspace, \"memory\"))",
            "com.androidharness.app.tools.listMemoryTopics(workspace, projectConfig.memory.topics)",
            "selectedSkillStore.enabled().sortedBy { it.name }.forEach { meta ->",
            "field(selectedSkillStore.viewFingerprint(HarnessEnvironmentPrompt.SKILL))",
            "field(if (repoMapEnabled) runCatching { host.repoMap?.getMap(workspace, 10_000) }.getOrNull() else null)",
            "field((workspace as? ChatWorkspaceFs)?.let { WorkspaceToolRouting.instructions(it) })",
            "field(host.universalMemory?.isEnabled(sessionId)?.toString())",
            "val inputs = SystemKeyInputs(",
            "cavemanIntensity = prefixSettings.cavemanIntensity.name,",
            "enabledSkillNames = selectedSkillStore.enabled().map { it.name },",
            "skillCatalogHash = FrozenSystemCache.sha256(selectedSkillStore.catalog()),",
            "projectConfig.prompt(runContext.agent) + projectConfig.autoLoad.joinToString(\",\")",
            "workspaceDisplayPath = keyWorkspacePath,",
            "conversation.effectiveInstructions(chatInstructions) +",
            "settingsHash = FrozenSystemCache.sha256(prefixSettings.hashInput(",
            "worldBookPlan.frozenPrepend + \"\\u0000\" + worldBookPlan.frozenAppend",
            "bodiesHash = bodiesHash,",
            "templateVersion = FrozenSystemCache.TEMPLATE_VERSION,",
            "return host.frozenSystemCache.getOrBuild(sessionId, inputs) {",
            "includeVolatile = false)",
            "includeVolatileMemory = false) +",
            "(if (pinnedInstructions.isBlank()) \"\" else \"\\n\\nPinned user instructions:\\n\$pinnedInstructions\")",
            "append(worldBookPlan.frozenPrepend).append(\"\\n\\n\")",
            "append(\"\\n\\n\").append(worldBookPlan.frozenAppend)",
            "host.registry.get(\"visual_guide\") != null) {",
            "com.androidharness.app.core.response.RichResponse.INSTRUCTIONS,",
            "com.androidharness.app.core.response.RichResponse.COMPACT_INSTRUCTIONS,",
            "if (conversation.isChat) components",
            "else com.androidharness.app.caveman.CavemanPolicy.apply(",
        )
        var previous = -1
        for (literal in literals) {
            val index = prompt.indexOf(literal)
            assertTrue("missing or out of order: $literal", index > previous)
            previous = index
        }
    }

    @Test
    fun hostSeamReadsEngineMembersAtCallTime() {
        val prompt = source("RunSystemPrompt.kt")
        for (wiring in listOf(
            "val frozenSystemCache: FrozenSystemCache",
            "val registry: com.androidharness.app.tools.ToolRegistry",
            "val skills: com.androidharness.app.skills.SkillStore",
            "val universalMemory: com.androidharness.app.data.MemoryRepository?",
            "val repoMap: com.androidharness.app.repomap.RepoMapCache?",
            "SystemPrompts.Host(host.registry, host.skills, host.universalMemory, host.repoMap)",
        )) {
            assertTrue(wiring, prompt.contains(wiring))
        }
        // Both prompt builds go through the same Host values the engine
        // delegates used, so selectedSkills still defaults to the
        // engine skills store scoped to the workspace.
        assertEquals(
            2,
            Regex("SystemPrompts\\.Host\\(host\\.registry, host\\.skills, host\\.universalMemory, host\\.repoMap\\)")
                .findAll(prompt).count(),
        )
    }

    @Test
    fun disabledAgentContextReturnsEmpty() = runBlocking {
        val skills = skills()
        val dir = Files.createTempDirectory("run-system-prompt-workspace").toFile()
        val actual = runPrompt(
            host(skills), skills, ConversationConfig(), FileFs(dir),
            agentContextEnabled = false,
        )
        assertEquals("", actual)
    }

    @Test
    fun frozenChatAssemblyBytesAreExact() = runBlocking {
        val skills = skills()
        val host = host(skills)
        val dir = Files.createTempDirectory("run-system-prompt-workspace").toFile()
        val conversation = ConversationConfig(
            kind = ConversationKind.CHAT,
            personalizationEnabled = false,
        )
        val plan = WorldBook.Match(frozenPrepend = "PRE", frozenAppend = "APP")
        val actual = runPrompt(host, skills, conversation, FileFs(dir), worldBookPlan = plan)
        val base = SystemPrompts.chatSystemPrompt(
            SystemPrompts.Host(host.registry, host.skills, host.universalMemory, host.repoMap),
            "session", SearchDepth.AUTO, conversation,
            ImageFrequency.DEFAULT, "", includeVolatile = false,
        )
        // Worldbook frozen text wraps the base with exactly one blank
        // line each side; Chat skips pinned instructions and caveman.
        assertEquals("PRE\n\n$base\n\nAPP", actual)
        // Same session and inputs serve the frozen bytes again.
        assertEquals(actual, runPrompt(host, skills, conversation, FileFs(dir), worldBookPlan = plan))
    }

    @Test
    fun frozenCodeAssemblyBytesAreExact() = runBlocking {
        val skills = skills()
        val host = host(skills)
        val dir = Files.createTempDirectory("run-system-prompt-workspace").toFile()
        File(dir, "AGENTS.md").writeText("Project rule one.\n")
        val conversation = ConversationConfig(personalizationEnabled = false)
        val plan = WorldBook.Match(frozenPrepend = "PRE", frozenAppend = "APP")
        val actual = runPrompt(
            host, skills, conversation, FileFs(dir),
            pinnedInstructions = "Always cite files.", worldBookPlan = plan,
        )
        val base = SystemPrompts.systemPrompt(
            SystemPrompts.Host(host.registry, host.skills, host.universalMemory, host.repoMap),
            FileFs(dir), repoMapEnabled = false, sessionId = "session",
            memoryAllowed = false, includeVolatileMemory = false,
        ) + "\n\nPinned user instructions:\nAlways cite files."
        // Caveman uninstalled is the identity transform, so the frozen
        // bytes are exactly the worldbook-wrapped base.
        assertEquals("PRE\n\n$base\n\nAPP", actual)
        assertTrue(actual.contains("Project rule one."))
        assertEquals(
            actual,
            runPrompt(
                host, skills, conversation, FileFs(dir),
                pinnedInstructions = "Always cite files.", worldBookPlan = plan,
            ),
        )
    }

    @Test
    fun blankPinnedVariantsDoNotRebuild() = runBlocking {
        val skills = skills()
        val host = host(skills)
        val dir = Files.createTempDirectory("run-system-prompt-workspace").toFile()
        val conversation = ConversationConfig(personalizationEnabled = false)
        val first = runPrompt(host, skills, conversation, FileFs(dir), pinnedInstructions = "  ")
        // Blank pinned instructions append nothing, so "" must serve
        // the pinned bytes instead of rebuilding system[0].
        assertEquals(first, runPrompt(host, skills, conversation, FileFs(dir), pinnedInstructions = ""))
        assertNull(host.frozenSystemCache.lastRebuildFields("session"))
    }

    @Test
    fun multiWorkspaceBindingAndRepoMapChangesDoNotRebuild() = runBlocking {
        val skills = skills()
        val host = host(skills)
        val dirA = Files.createTempDirectory("run-system-prompt-a").toFile()
        val dirB = Files.createTempDirectory("run-system-prompt-b").toFile()
        fun multi(bCanEdit: Boolean) = ChatWorkspaceFs(
            "a",
            listOf(
                ChatWorkspaceBinding("a", "Alpha", true, FileFs(dirA)),
                ChatWorkspaceBinding("b", "Beta", bCanEdit, FileFs(dirB)),
            ),
        )
        val conversation = ConversationConfig(personalizationEnabled = false)
        val first = runPrompt(host, skills, conversation, multi(false))
        // Binding edit flags ride the volatile routing body (deferred)
        // and the repo map never enters multi-workspace bytes, so
        // neither change may rebuild the frozen prefix.
        assertEquals(
            first,
            runPrompt(host, skills, conversation, multi(true), repoMapEnabled = true),
        )
        assertNull(host.frozenSystemCache.lastRebuildFields("session"))
    }
}

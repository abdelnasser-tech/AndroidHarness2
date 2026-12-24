package com.androidharness.app.agent

import com.androidharness.app.tools.WorkspaceToolRouting
import com.androidharness.app.workspace.ChatWorkspaceFs
import com.androidharness.app.workspace.WorkspaceFs

/**
 * Frozen run system-prompt assembly extracted verbatim from AgentEngine
 * (god-object slice): exact inserted-body hashing (bodiesHash),
 * SystemKeyInputs construction, the FrozenSystemCache getOrBuild
 * frozen build (Chat/Code base prompt, worldbook frozen prepend/append,
 * components swap, caveman transform). Engine dependencies arrive
 * through [Host] (the engine's own frozen cache and constructor
 * values, read at call time), so the frozen prefix bytes and every
 * SystemKeyInputs field are identical to the in-engine code. This is
 * cache-prefix orchestration: key fields, hash inputs, assembly order
 * and wording must not change without treating it as a deliberate
 * prefix rebuild.
 */
internal object RunSystemPrompt {

    /** Engine dependencies for [runSystemPrompt]. */
    internal class Host(
        val frozenSystemCache: FrozenSystemCache,
        val registry: com.androidharness.app.tools.ToolRegistry,
        val skills: com.androidharness.app.skills.SkillStore,
        val universalMemory: com.androidharness.app.data.MemoryRepository?,
        val repoMap: com.androidharness.app.repomap.RepoMapCache?,
    )

    suspend fun runSystemPrompt(
        host: Host,
        agentContextEnabled: Boolean,
        conversation: com.androidharness.app.data.ConversationConfig,
        prefixSettings: PrefixSettings,
        pinnedInstructions: String,
        selectedSkillStore: com.androidharness.app.skills.SkillStore,
        projectConfig: com.androidharness.app.config.HarnessConfig,
        runContext: com.androidharness.app.config.ConfigRunContext,
        repoMapEnabled: Boolean,
        workspace: WorkspaceFs,
        sessionId: String,
        searchDepth: com.androidharness.app.data.SearchDepth,
        chatImageFrequency: com.androidharness.app.data.ImageFrequency,
        chatInstructions: String,
        worldBookPlan: com.androidharness.app.data.WorldBook.Match,
    ): String {
        if (!agentContextEnabled) return ""
        // Exact inserted bodies are keyed, so a body edit rebuilds once
        // with correct attribution and an unrelated toggle never drags
        // pending body edits in or flip-flops them. Chat bodies are
        // already fully keyed by conversation/settings hashes.
        val bodiesHash = if (conversation.isChat) "" else FrozenSystemCache.sha256(buildString {
            fun field(v: String?) { append(v?.length ?: -1).append(':'); if (v != null) append(v); append(';') }
            field(PromptBlocks.readWorkspaceDoc(workspace, "AGENTS.md") ?: PromptBlocks.readWorkspaceDoc(workspace, "HARNESS.md"))
            field(PromptBlocks.readWorkspaceDoc(workspace, "memory"))
            field(runCatching {
                com.androidharness.app.tools.listMemoryTopics(workspace, projectConfig.memory.topics)
                    .joinToString(",")
            }.getOrDefault(""))
            selectedSkillStore.enabled().sortedBy { it.name }.forEach { meta ->
                field(meta.name); field(selectedSkillStore.viewFingerprint(meta.name))
            }
            field(selectedSkillStore.viewFingerprint(HarnessEnvironmentPrompt.SKILL))
            field(if (repoMapEnabled) runCatching { host.repoMap?.getMap(workspace, 10_000) }.getOrNull() else null)
            field((workspace as? ChatWorkspaceFs)?.let { WorkspaceToolRouting.instructions(it) })
            field(host.universalMemory?.isEnabled(sessionId)?.toString())
        })
        // Canonicalize key inputs to what can actually move frozen
        // bytes, so byte-neutral state changes never rebuild
        // system[0] and re-bill the warm history behind it:
        // - Multi-workspace bytes carry the primary workspace path
        //   plus routing instructions for every binding; the routing
        //   text is already a volatile body (bodiesHash, deferred),
        //   so keying the composite displayPath (all bindings, edit
        //   flags) forced a rebuild on any binding change that the
        //   volatile deferral exists to absorb.
        // - The repo map never enters multi-workspace bytes (the
        //   recursion forces it off) or SSH bytes (skipped), so
        //   toggling it there is byte-neutral.
        // - Code memory bytes gate on memoryOn (personalization AND
        //   universal memory enabled); with universal memory off,
        //   toggling personalization alone moves no bytes.
        // - Blank pinned instructions append nothing.
        val keyWorkspacePath = (workspace as? ChatWorkspaceFs)?.primary?.fs?.displayPath
            ?: workspace.displayPath
        val keyRepoMapEnabled = repoMapEnabled && workspace !is ChatWorkspaceFs &&
            workspace !is com.androidharness.app.workspace.SshFs
        val keyMemoryAllowed = if (conversation.isChat) conversation.personalizationEnabled
            else conversation.personalizationEnabled &&
                host.universalMemory?.isEnabled(sessionId) != false
        val inputs = SystemKeyInputs(
            isChat = conversation.isChat,
            cavemanInstalled = prefixSettings.cavemanInstalled,
            cavemanIntensity = prefixSettings.cavemanIntensity.name,
            // Wenyan is byte-neutral at OFF (no caveman block);
            // canonicalize so toggling it cannot rebuild Code.
            cavemanWenyan = prefixSettings.cavemanWenyan &&
                prefixSettings.cavemanIntensity !=
                com.androidharness.app.caveman.CavemanIntensity.OFF,
            pinnedInstructions = pinnedInstructions.ifBlank { "" },
            enabledSkillNames = selectedSkillStore.enabled().map { it.name },
            skillCatalogHash = FrozenSystemCache.sha256(selectedSkillStore.catalog()),
            projectConfigHash = FrozenSystemCache.sha256(
                projectConfig.prompt(runContext.agent) + projectConfig.autoLoad.joinToString(",")),
            repoMapEnabled = keyRepoMapEnabled,
            memoryAllowed = keyMemoryAllowed,
            workspaceDisplayPath = keyWorkspacePath,
            searchDepth = searchDepth.name,
            imageFrequency = com.androidharness.app.core.ChatExperience
                .effectiveImageFrequency(conversation.imageFrequency, chatImageFrequency).name,
            conversationHash = FrozenSystemCache.sha256(
                (conversation.agent?.let { com.androidharness.app.data.ChatAgentPolicy.promptHashInput(it) } ?: "") +
                    conversation.effectiveInstructions(chatInstructions) +
                    conversation.personalizationEnabled),
            settingsHash = FrozenSystemCache.sha256(prefixSettings.hashInput(
                isChat = conversation.isChat,
                componentsSwapPossible = host.registry.get("visual_guide") != null,
            )),
            agentContextEnabled = agentContextEnabled,
            worldBookSystemHash = FrozenSystemCache.sha256(
                worldBookPlan.frozenPrepend + "\u0000" + worldBookPlan.frozenAppend),
            bodiesHash = bodiesHash,
            templateVersion = FrozenSystemCache.TEMPLATE_VERSION,
        )
        return host.frozenSystemCache.getOrBuild(sessionId, inputs) {
            val base = if (conversation.isChat) SystemPrompts.chatSystemPrompt(
                SystemPrompts.Host(host.registry, host.skills, host.universalMemory, host.repoMap),
                sessionId, searchDepth, conversation,
                chatImageFrequency, chatInstructions, includeVolatile = false)
            else SystemPrompts.systemPrompt(
                SystemPrompts.Host(host.registry, host.skills, host.universalMemory, host.repoMap),
                workspace,
                repoMapEnabled = repoMapEnabled, sessionId = sessionId,
                memoryAllowed = conversation.personalizationEnabled,
                includeVolatileMemory = false) +
                (if (pinnedInstructions.isBlank()) "" else "\n\nPinned user instructions:\n$pinnedInstructions")
            val assembled = buildString {
                if (worldBookPlan.frozenPrepend.isNotBlank()) {
                    append(worldBookPlan.frozenPrepend).append("\n\n")
                }
                append(base)
                if (worldBookPlan.frozenAppend.isNotBlank()) {
                    append("\n\n").append(worldBookPlan.frozenAppend)
                }
            }
            // Components swap folded into the frozen build and key
            // (componentsOnDemand is in settingsHash): the compact
            // catalog needs visual_guide, which is a core tool when
            // the registry carries it.
            val components = if (prefixSettings.componentsOnDemand &&
                host.registry.get("visual_guide") != null) {
                assembled.replace(
                    com.androidharness.app.core.response.RichResponse.INSTRUCTIONS,
                    com.androidharness.app.core.response.RichResponse.COMPACT_INSTRUCTIONS,
                )
            } else assembled
            if (conversation.isChat) components
            else com.androidharness.app.caveman.CavemanPolicy.apply(
                components,
                installed = prefixSettings.cavemanInstalled,
                intensity = prefixSettings.cavemanIntensity,
                wenyan = prefixSettings.cavemanWenyan,
            )
        }
    }
}

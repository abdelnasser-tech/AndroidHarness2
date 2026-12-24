package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.put

/**
 * Run-setup head extracted verbatim from AgentEngine.prepareRun
 * (god-object slice): the one settings snapshot, project config and
 * skill freeze, run context and session-start/message hooks, the
 * serialized event emitter and blocked-prompt exit, then the
 * prefix-settings snapshot, context budget and anchored-estimation
 * state. Engine dependencies arrive through [Host] (the engine's own
 * settings reader, configuration loader, skill store, plugin hooks,
 * hook-context builder and learned-ratio reader, read at call time),
 * so hook order, start notes, prefix settings and budget are
 * identical to the in-engine code. The hook/emitter body still runs
 * inside `withContext(runContext)`; prepareRun re-enters that same
 * context element for the remaining setup, exactly the context the
 * original single withContext block ran in. PrefixSettings and the
 * budget feed the frozen prefix, so their inputs must not change
 * here.
 */
internal object PrepareRunHead {

    /** Engine dependencies for [prepare]. */
    internal class Host(
        val cavemanSettings: suspend () -> com.androidharness.app.data.AppSettings,
        val configuration: suspend (WorkspaceFs) -> com.androidharness.app.config.HarnessConfig,
        val skills: com.androidharness.app.skills.SkillStore,
        val pluginHooks: com.androidharness.app.config.PluginHooks?,
        val hookContext: (String, WorkspaceFs, PermissionMode, AgentMode,
            com.androidharness.app.config.HarnessConfig, ProviderConfig, String,
            RequestOptions) -> com.androidharness.app.config.HookContext,
        val learnedCharsPerToken: suspend () -> Map<String, Double>,
    )

    /** Everything the head builds; null from [prepare] means blocked. */
    internal class Head(
        val projectConfig: com.androidharness.app.config.HarnessConfig,
        val selectedSkillStore: com.androidharness.app.skills.SkillStore,
        val runContext: com.androidharness.app.config.ConfigRunContext,
        val earlyNotices: MutableList<String>,
        val hook: suspend (String, kotlinx.serialization.json.JsonObject) ->
            com.androidharness.app.config.HookResult,
        val hooksActive: Boolean,
        val startNotes: String,
        val emit: suspend (AgentEvent) -> Unit,
        val config: ProviderConfig,
        val replySettings: com.androidharness.app.data.AppSettings,
        val prefixSettings: PrefixSettings,
        val localChat: Boolean,
        val budget: ContextBudget,
        val agentContextEnabled: Boolean,
        val learnedRatios: Map<String, Double>,
        val estimateAnchor: ContextEstimator.Anchor?,
        val pendingRequestChars: Long,
        val pendingImageTokens: Int,
        val roundsSinceCompaction: Int,
        val compactionsThisRun: Int,
        val successfulKeyId: String?,
        val successfulKeySlot: Int?,
    )

    suspend fun prepare(
        host: Host,
        sessionId: String,
        config: ProviderConfig,
        apiKey: String,
        history: List<ChatMessage>,
        permissionMode: suspend () -> PermissionMode,
        workspace: WorkspaceFs,
        options: RequestOptions,
        maxContextTokens: Int,
        mode: AgentMode,
        conversation: com.androidharness.app.data.ConversationConfig,
        projectConfiguration: com.androidharness.app.config.HarnessConfig?,
        pluginsApproved: Boolean,
        durableEvent: (suspend (AgentEvent) -> Unit)?,
        sendEvent: suspend (AgentEvent) -> Unit,
    ): Head? {
        // One settings snapshot per run, read before skill freeze: the
        // read also refreshes the caveman/disabled atomics the store
        // consults, so catalog, style block, and frozen key agree even
        // on the first run after process start or a just-made toggle.
        val runSettings = host.cavemanSettings()
        val loadedConfig = (if (conversation.isChat) com.androidharness.app.config.HarnessConfig()
            else projectConfiguration ?: host.configuration(workspace))
            // Settings-disabled skills leave the plugin summary too, not
            // just the catalog: the loader cannot see Settings toggles.
            .hidingDisabledSkills(runSettings.disabledSkills)
        val projectConfig = if (pluginsApproved) loadedConfig
            else loadedConfig.copy(plugins = emptyList(), languageServers = emptyList(), pluginBins = emptyList(),
                // The summary must not promise components this run stripped.
                pluginSummaries = loadedConfig.pluginSummaries.map {
                    it.copy(commands = emptyList(), hooks = 0, languageServers = emptyList())
                })
        val selectedSkillStore = withContext(kotlinx.coroutines.Dispatchers.IO) {
            host.skills.forWorkspace(workspace).configured(projectConfig).freeze()
        }
        val runContext = com.androidharness.app.config.ConfigRunContext(projectConfig, selectedSkillStore, host.pluginHooks,
            hookRun = host.hookContext(sessionId, workspace, permissionMode(), mode, projectConfig, config, apiKey, options))
        return withContext(runContext) {
        // Hook messages raised before the event emitter exists are shown once it does.
        val earlyNotices = mutableListOf<String>()
        suspend fun hook(name: String, event: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap())) =
            runContext.fire(name, event).also { earlyNotices += it.messages }
        val hooksActive = projectConfig.plugins.isNotEmpty() && host.pluginHooks != null
        val sessionStartKey = com.androidharness.app.config.SessionStartHookCache.key(
            sessionId = sessionId,
            workspacePath = workspace.displayPath,
            pluginFingerprint = projectConfig.plugins.joinToString(",") { plugin ->
                plugin.name + ":" + plugin.commands.size + ":" + plugin.hooks.sorted().joinToString("+")
            },
            permissionMode = permissionMode().name,
        )
        val cachedSessionStart = if (hooksActive) {
            com.androidharness.app.config.SessionStartHookCache.instructions(sessionStartKey)
        } else null
        val started = when {
            !hooksActive -> com.androidharness.app.config.HookResult()
            cachedSessionStart != null -> {
                android.util.Log.i("HarnessDispatch", "hook event=session.start cached, skipped")
                com.androidharness.app.config.HookResult(instructions = cachedSessionStart)
            }
            else -> hook(com.androidharness.app.config.HookEvents.SESSION_START, kotlinx.serialization.json.buildJsonObject {
                put("source", if (history.any { it.role == Role.ASSISTANT }) "resume" else "startup")
            }).also { result ->
                com.androidharness.app.config.SessionStartHookCache.store(sessionStartKey, result.instructions)
            }
        }
        val received = if (!hooksActive) com.androidharness.app.config.HookResult() else hook(com.androidharness.app.config.HookEvents.MESSAGE, kotlinx.serialization.json.buildJsonObject {
            put("message", runContext.redact(history.lastOrNull { it.role == Role.USER }?.text.orEmpty()))
        })
        val startNotes = listOf(started.instructions, received.instructions).filter(String::isNotBlank).joinToString("\n").let { if (it.isBlank()) "" else "\n\n$it" }
        var config = config
        // Parallel subagents emit from async children, plain flow{} forbids
        // cross-coroutine emission even when serialized, channelFlow exists
        // for exactly this. The local shim keeps every emit(...) call site.
        val eventMutex = Mutex()
        suspend fun emit(event: AgentEvent) {
            eventMutex.withLock {
                if (durableEvent != null) durableEvent(event) else sendEvent(event)
            }
        }
        earlyNotices.forEach { emit(AgentEvent.Notice(it)) }
        earlyNotices.clear()
        val blockedPrompt = received.denied ?: runContext.stopRequested.get()
        if (blockedPrompt != null) {
            emit(AgentEvent.Notice("Prompt blocked by a plugin hook: $blockedPrompt"))
            emit(AgentEvent.Finished())
            return@withContext null
        }
        // Rebuilt when Full access toggles, because the path rules the model
        // is told about change with it.
        var replySettings = runSettings
        // Prefix-relevant settings freeze for this run; unrelated mid-run
        // settings writes must not rebuild the system prompt or tool set
        // between rounds. Non-prefix fields stay live. See PrefixSettings.
        val prefixSettings = PrefixSettings.from(replySettings)
        val localChat = com.androidharness.app.local.LocalModelCatalog.isLocal(config.id)
        // RunManager already folded in a self-hosted server's real context; never raise past it.
        // Lowered mid-run when the server rejects a request as too long and names its real window.
        // One holder for the limit and the recovery state: a new local here would be saved at
        // every suspension point of this method, which is already near the JVM size limit.
        val budget = ContextBudget(ChatContextPolicy.runLimit(conversation.isChat, maxContextTokens,
            options.modelCatalogs[config.id]?.firstOrNull { it.id == config.model }?.contextTokens,
            replySettings.learnedContextLimits[TextFileWrites.modelKey(config.id, config.model)], localChat))
        val agentContextEnabled = !localChat || replySettings.localModelAgentContext
        // Anchored estimation and compaction hysteresis state for this run.
        // The anchor is the provider's last counted input for the exact
        // serialized size sent; ratios are learned per provider and model.
        var learnedRatios: Map<String, Double> =
            runCatching { host.learnedCharsPerToken() }.getOrDefault(emptyMap())
        var estimateAnchor: ContextEstimator.Anchor? =
            CachePrefixLogger.storedAnchor(sessionId,
                TextFileWrites.modelKey(config.id, config.model))?.let {
                ContextEstimator.Anchor(it.modelKey, it.inputTokens, it.chars, it.imageTokens)
            }
        var pendingRequestChars = 0L
        var pendingImageTokens = 0
        var roundsSinceCompaction = Int.MAX_VALUE / 2
        var compactionsThisRun = 0
        // Saved-key identity that actually served a main request this run,
        // reported on usage after rotation failover; keepalive reuses it.
        var successfulKeyId: String? = null
        var successfulKeySlot: Int? = null
        Head(
            projectConfig, selectedSkillStore, runContext, earlyNotices, ::hook,
            hooksActive, startNotes, ::emit, config, replySettings, prefixSettings,
            localChat, budget, agentContextEnabled, learnedRatios, estimateAnchor,
            pendingRequestChars, pendingImageTokens, roundsSinceCompaction,
            compactionsThisRun, successfulKeyId, successfulKeySlot,
        )
        }
    }
}

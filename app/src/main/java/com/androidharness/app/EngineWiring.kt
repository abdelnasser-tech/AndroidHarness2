package com.androidharness.app

import com.androidharness.app.agent.AgentEngine
import com.androidharness.app.llm.ProviderFactory
import com.androidharness.app.llm.effectiveApiKey
import kotlinx.coroutines.flow.first

/**
 * God-object slice 3: routed-provider and engine wiring extracted
 * verbatim from AppContainer. The container keeps the same call sites
 * ([AppContainer.routedProvider] delegates here, `engine` is built
 * here) and every lambda resolves the same container members at the
 * same time as before, so provider routing, fallback consent, key
 * handling, and engine construction are byte-identical. Meta sticky
 * routing, hashed prompt_cache_key/safety_identifier, and
 * exact-origin rules live in the provider layer and are untouched.
 */

internal fun AppContainer.buildRoutedProvider(): com.androidharness.app.llm.LlmProvider =
        com.androidharness.app.llm.FallbackProvider(
                factory = ProviderFactory::create,
                resolve = { target ->
                    // A configured fallback target is explicit user consent.
                    // Do not silently disqualify it when the live catalog is
                    // stale, unloaded, filtered, or temporarily missing it.
                    providers.providers.first().firstOrNull { it.id == target.providerId && it.enabled }
                        ?.copy(model = target.model)
                },
                keyFor = { config ->
                    if (config.id == com.androidharness.app.llm.HarnessProvider.ID) providers.harnessApiKey()
                    else {
                        val live = providers.providers.first().firstOrNull { it.id == config.id }
                        if (live == null || live.baseUrl.trimEnd('/') != config.baseUrl.trimEnd('/') || live.type != config.type) ""
                        else config.effectiveApiKey(providers.apiKey(config.id))
                    }
                },
                destination = { config ->
                    if (config.id == com.androidharness.app.llm.HarnessProvider.ID)
                        com.androidharness.app.llm.HarnessProvider.pool[config.model]?.baseUrl ?: config.baseUrl
                    else config.baseUrl
                },
                currentStallTimeoutMs = {
                    com.androidharness.app.agent.StreamRetrier.stallTimeoutMs(settings.settings.first().streamStallTimeoutSeconds)
                },
        )

internal fun AppContainer.buildEngine(): AgentEngine = AgentEngine(
        providerFactory = { routedProvider() },
        registry = registry,
        checkpointer = checkpoints,
        imageStore = images,
        linuxEnv = linuxEnv,
        shizuku = shizuku,
        skills = skills,
        resolveConfiguration = { configuration.load(it) },
        pluginHooks = pluginHooks,
        markBufferedToolCalls = { settings.markBufferedToolCalls(it) },
        markFileBlocksDeclined = { settings.markFileBlocksDeclined(it) },
        learnContextLimit = { key, tokens -> settings.learnContextLimit(key, tokens) },
        learnedCharsPerToken = { settings.settings.first().learnedCharsPerToken },
        learnCharsPerToken = { key, ratio -> settings.learnCharsPerToken(key, ratio) },
        functionalProviders = { providers.providers.first() },
        functionalApiKey = { providers.apiKey(it) },
        worldBookFallbacks = {
            com.androidharness.app.data.WorldBook.fallbacks(
                workspace.appPrivateRoot, java.io.File(appContext.filesDir, "skills"),
                workspace.sharedFolder,
                java.io.File(workspace.sharedFolder.parentFile, "AndroidHarness"))
        },
        todoStore = todoStore,
        repoMap = repoMap,
        cavemanSettings = { settings.settings.first().also { cavemanSettings.set(it); disabledSkills.set(it.disabledSkills) } },
        configuredSubagent = {
            com.androidharness.app.agent.SubagentConfiguration.configured(
                settings.settings.first(), providers.providers.first(), providers::apiKey,
            )?.let { connection ->
                com.androidharness.app.agent.SubagentConnection(
                    providers.resolveHarnessConfig(connection.config), connection.apiKey,
                )
            }
        },
        prepareGitHub = { github.refreshIfNeeded() },
        deviceAccess = deviceAccess,
        universalMemory = memory,
        chatOnlyTools = listOf(com.androidharness.app.tools.ReadChatTextTool(sessions::messages),
            com.androidharness.app.tools.ReadScreenTool(),
            com.androidharness.app.tools.ViewChatImageTool(images),
            com.androidharness.app.tools.BrowserReadTool(browser),
            com.androidharness.app.tools.SearchChatsTool { query, fuzzy, limit, offset ->
                sessions.searchRecallMessages(query, fuzzy, limit, offset)
            }.apply { canAccess = ::canRecallChat },
            com.androidharness.app.tools.RecentChatsTool(sessions.sessions).apply { canAccess = ::canRecallChat },
            com.androidharness.app.tools.ReadChatSnippetTool(sessions::messages, sessions::session).apply { canAccess = ::canRecallChat },
            com.androidharness.app.tools.OfferCodeHandoffTool(),
            com.androidharness.app.tools.GitHubApiTool(fetchClient) { github.accessToken() },
            com.androidharness.app.tools.GitHubSearchTool(fetchClient) { github.accessToken() },
            com.androidharness.app.tools.GitHubFileTool(fetchClient) { github.accessToken() }) +
            // Resolved on each call: the manager is declared below.
            com.androidharness.app.tools.ReminderTools.all({ reminders }, { clockAlarms }),
        remindersEnabled = { settings.settings.first().chatRemindersEnabled },
        imageText = imageText,
        imageTextEnabled = { settings.settings.first().readImageText },
        // No-backup storage: snapshots hold prompt text, and a restored
        // chat on a new device rebuilds them once instead of importing
        // another device's frozen bytes.
        prefixSnapshotDir = java.io.File(appContext.noBackupFilesDir, "prefix-snapshots"),
        keepalivePrefixDir = java.io.File(appContext.noBackupFilesDir, "keepalive-prefix"),
    )

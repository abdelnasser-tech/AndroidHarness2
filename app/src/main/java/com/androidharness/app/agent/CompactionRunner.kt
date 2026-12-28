package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.llm.LlmProvider
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.StreamEvent
import com.androidharness.app.llm.effectiveApiKey
import kotlinx.coroutines.CancellationException

/**
 * Compaction cluster extracted verbatim from AgentEngine (god-object
 * slice): the fold itself — overflow learning/notice, functional MEMORY
 * model resolution, summary-model window sizing, retained-tail budget,
 * warm-prefix replay vs transcript path, summary request with its usage
 * row, and the Compacted event. Engine dependencies arrive through
 * [Host] providers read at call time, so fold economics, thresholds,
 * summary prompt bytes, event order, and every error string are
 * identical to the in-engine code; the summary request still appends at
 * the history tail and the post-fold prefix is the same bytes.
 */
internal object CompactionRunner {

    /** Engine dependencies for [compact], read at call time. */
    internal class Host(
        val providerFactory: (ProviderConfig) -> LlmProvider,
        val cavemanSettings: suspend () -> com.androidharness.app.data.AppSettings,
        val functionalProviders: suspend () -> List<ProviderConfig>,
        val functionalApiKey: (String) -> String?,
        val learnContextLimit: suspend (String, Int) -> Unit,
        val stallSettingMs: suspend () -> Long,
        val imageEstimateTokens: Int,
        /** Bounded keepalive timing detail for the compaction row. */
        val keepaliveDiagnostic: (String) -> String? = { null },
    )

    /** Summarize old history into one message when the context is nearly full. */
    suspend fun compact(
        host: Host,
        provider: LlmProvider, config: ProviderConfig, apiKey: String,
        working: List<ChatMessage>, configuredContextTokens: Int, sessionId: String,
        chat: Boolean,
        compactThreshold: Int,
        overflow: ContextOverflow.Recovery,
        harnessFunctional: com.androidharness.app.data.FunctionalModelsConfig =
            com.androidharness.app.data.FunctionalModelsConfig(),
        catalogContextFor: (ProviderConfig) -> Long? = { null },
        /** Exact main prefix for a warm summary; used whenever the summary
         * model is the main model on the same endpoint and wire. */
        warmPrefix: HistoryCompactor.WarmPrefix? = null,
        /** System plus tool tokens resent every round; out of the retained budget. */
        fixedOverheadTokens: Int = 0,
        /** Repeat or overflow cut: retain a much smaller tail. */
        deepen: Boolean = false,
        charsPerToken: Double = ContextEstimator.DEFAULT_CHARS_PER_TOKEN,
        /** Prefix diff of the current main request, for the compaction row label. */
        prefixDiff: String? = null,
        emit: suspend (AgentEvent) -> Unit,
    ): List<ChatMessage>? {
        if (overflow.forceCompaction) {
            // Keeps the window a server named, so the next run budgets against it from the start.
            overflow.learned?.let { runCatching { host.learnContextLimit(overflow.key, it) } }
            emit(AgentEvent.Notice(overflow.notice()))
        }
        emit(AgentEvent.Compacting("Summarizing earlier messages…"))
        return try {
            // Functional MEMORY override (issue #157); unset keeps run model.
            val functional = host.cavemanSettings().functionalModels.mergedWith(harnessFunctional)
            val resolvedMemory = if (functional.isEmpty) null else
                com.androidharness.app.data.FunctionalModelResolver.resolve(
                    com.androidharness.app.data.FunctionalFunction.MEMORY, functional,
                    host.functionalProviders(), config, ThinkingLevel.OFF, HistoryCompactor.MAX_SUMMARY_TOKENS)
            val memoryConfig = resolvedMemory?.config ?: config
            val memoryProvider = if (memoryConfig.id == config.id && memoryConfig.model == config.model)
                provider else host.providerFactory(memoryConfig)
            val memoryKey = if (memoryConfig.id == config.id) apiKey
                else memoryConfig.effectiveApiKey(host.functionalApiKey(memoryConfig.id))
            val settings = host.cavemanSettings()
            // Chunk and output sizing follow the actual summary model:
            // configured setting lowered by catalog/server and learned limits.
            val summaryContextTokens = ChatContextPolicy.summaryLimit(configuredContextTokens,
                catalogContextFor(memoryConfig),
                com.androidharness.app.llm.ModelsDev.entry(
                    com.androidharness.app.llm.ModelsDev.providerKeyFor(memoryConfig.baseUrl),
                    memoryConfig.model)?.contextTokens,
                com.androidharness.app.llm.ServerContext.tokens(memoryConfig, memoryKey),
                settings.learnedContextLimits[TextFileWrites.modelKey(memoryConfig.id, memoryConfig.model)])
            val thinkingOverride = resolvedMemory?.takeIf {
                it.source != com.androidharness.app.data.FunctionalSource.INHERITED }?.thinking
            val maxSummaryTokens = resolvedMemory?.takeIf {
                it.source != com.androidharness.app.data.FunctionalSource.INHERITED }?.maxTokens
            // Retained tail filled by tokens, capped at
            // AutoCompaction.MAX_RETAINED_TAIL_TOKENS: the tail is a
            // cold prefix on the first post-fold request, so retaining
            // toward half a large trigger billed hundreds of thousands
            // of uncached tokens per fold.
            val summaryAllowance = (HistoryCompactor.acceptedSummaryChars(summaryContextTokens) /
                ContextEstimator.sanitized(charsPerToken)).toInt()
            val retainedBudget = AutoCompaction.retainedBudgetTokens(
                compactThreshold, fixedOverheadTokens, summaryAllowance, deepen)
            val messageTokens = working.map { message ->
                ContextEstimator.estimate(ContextEstimator.messageChars(message),
                    ContextEstimator.presentImages(message) * host.imageEstimateTokens,
                    charsPerToken, null, "")
            }
            var keepCount = AutoCompaction.retainedCount(
                messageTokens, working.map { it.role }, retainedBudget)
            if (keepCount >= working.size && working.size > 1) keepCount = working.size - 1
            val older = working.dropLast(keepCount)
            if (older.isEmpty()) {
                emit(AgentEvent.Error(if (chat) "This message is too large for the available context. Shorten it or choose a model with a larger context."
                    else "This chat is too large for the selected model. Run /compact or choose a model with a larger context."))
                null
            } else {
                // Warm replay whenever the summary model is the main
                // model on the same endpoint and wire. MEMORY generation
                // overrides apply to the warm options; they no longer
                // force a guaranteed-cold transcript. A different MEMORY
                // model takes the transcript path sized to its own
                // window, and the usage row says so.
                val sameWire = HistoryCompactor.sameWire(config, memoryConfig)
                val warm = warmPrefix?.takeIf { sameWire }
                    ?.copy(retainedAnchor = working.getOrNull(working.size - keepCount)
                        ?.let { HistoryCompactor.retainedAnchor(it) })
                val coldReason = when {
                    !sameWire -> HistoryCompactor.ColdReason.DIFFERENT_MODEL
                    warm == null -> HistoryCompactor.ColdReason.NO_PREFIX
                    else -> HistoryCompactor.ColdReason.NO_PREFIX
                }
                var summaryPath = if (warm != null) HistoryCompactor.Path.WARM
                    else HistoryCompactor.Path.TRANSCRIPT
                var summaryColdReason: HistoryCompactor.ColdReason? =
                    if (warm != null) null else coldReason
                // Actual summary request + serving key, for identity
                // versus the last main baseline on the usage row.
                var requestInfo: HistoryCompactor.RequestInfo? = null
                var summaryKeyId: String? = null
                val summary = HistoryCompactor.summarize(memoryProvider, memoryConfig, memoryKey, older, summaryContextTokens, sessionId,
                    metaReasoningSummary = settings.metaReasoningSummary,
                    thinkingOverride = thinkingOverride,
                    temperature = resolvedMemory?.temperature,
                    maxSummaryTokens = maxSummaryTokens,
                    stallTimeoutMs = host.stallSettingMs(),
                    metaCacheRetention24h = settings.metaCacheRetention24h,
                    warm = warm,
                    coldReason = coldReason,
                    path = { path, reason ->
                        summaryPath = path
                        summaryColdReason = reason
                    },
                    onRequest = { info -> requestInfo = info },
                    charsPerToken = if (sameWire) charsPerToken else 3.0,
                    progress = { emit(AgentEvent.Compacting(it)) },
                    event = { event, cfg -> when (event) {
                        is StreamEvent.ProviderChanged -> emit(AgentEvent.ProviderChanged(event.config, event.reason, event.persistSelection))
                        is StreamEvent.Retrying -> emit(AgentEvent.Retrying(event.attempt, event.delayMs, event.reason))
                        is StreamEvent.KeySelected -> summaryKeyId = event.keyId
                        is StreamEvent.Usage -> {
                            // Identity of the actual summary request
                            // versus the last main baseline; the exact
                            // gate, not the capture, decides warm-exact.
                            val identity = requestInfo?.let {
                                compactionIdentity(sessionId, cfg, it, summaryKeyId,
                                    keepaliveDetail = runCatching {
                                        host.keepaliveDiagnostic(sessionId)
                                    }.getOrNull())
                            }
                            emit(AgentEvent.Usage(event.inputTokens, event.outputTokens, event.cachedInputTokens,
                            event.cacheWriteTokens, cfg.model, cfg.name, event.cacheReported, com.androidharness.app.llm.ModelsDev.exactCachePrices(cfg.baseUrl, cfg.model),
                            providerKey = com.androidharness.app.llm.ModelsDev.providerKeyFor(cfg.baseUrl),
                            providerId = cfg.id,
                            diagnostics = cacheDiagnosticsFor(cfg,
                                requestInfo?.options ?: RequestOptions(cacheClass = "compaction",
                                    cacheRoutingClass = if (summaryPath == HistoryCompactor.Path.WARM)
                                        warm?.options?.let { it.cacheRoutingClass ?: it.cacheClass } else null,
                                    cacheStrip = warm?.options?.cacheStrip ?: 0,
                                    metaCacheRetention24h = settings.metaCacheRetention24h),
                                event.inputTokens,
                                firstDiff = compactionCacheLabel(
                                    summaryPath, summaryColdReason, prefixDiff,
                                    exactReplay = identity?.gate?.exact == true,
                                    changedComponents = warm?.changedComponents.orEmpty() +
                                        identity?.gate?.changed.orEmpty(),
                                    unknownComponents = identity?.gate?.unknown
                                        ?: listOf("baseline")),
                                identityDetail = identity?.detail)))
                        }
                        else -> Unit
                    } })
                emit(AgentEvent.Compacted(summary, keepCount,
                    working.drop(working.size - keepCount).firstOrNull { it.id != null }?.id))
                listOf(ContextHygiene.summaryMessage(summary)) + working.takeLast(keepCount)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: TaskPaused) { throw e }
        catch (e: Exception) {
            emit(AgentEvent.Error(if (chat) "Compaction failed: ${e.message}. History was kept. Try sending again or choose another model."
                else "Compaction failed: ${e.message}. History was kept. Retry /compact or choose another model."))
            null
        }
    }
}

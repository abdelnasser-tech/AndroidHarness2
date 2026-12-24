package com.androidharness.app.llm

import com.androidharness.app.agent.RetryPolicy
import com.androidharness.app.agent.StreamRetrier
import com.androidharness.app.agent.TaskBudget
import com.androidharness.app.agent.ThinkingSpecs
import com.androidharness.app.agent.stallGuard
import com.androidharness.app.core.ChatMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.transform
import kotlin.coroutines.coroutineContext

internal enum class FallbackFailureKind { QUOTA, TRANSIENT, TERMINAL }

internal fun fallbackFailureKind(failure: StreamEvent.Failure, cause: Throwable? = null): FallbackFailureKind {
    // A policy block must not hop routes with the identical payload:
    // repeated violations restrict keys, and a fallback resend bills
    // the full cold input on the next model too.
    if (PolicyBlock.isBlock(failure) || PolicyBlock.isPolicyText(failure.message, failure.errorCode)) {
        return FallbackFailureKind.TERMINAL
    }
    if (failure.code == 401 || failure.code == 403) return FallbackFailureKind.TERMINAL
    val quotaCodes = setOf(HarnessFreeLimit.QUOTA_CODE, "insufficient_quota", "quota_exceeded", "credit_balance_too_low",
        "subscription_sharing_usage_limit_exceeded", "usage_limit_reached", "billing_hard_limit_reached")
    val quotaText = Regex("insufficient[_ ]quota|quota (?:is )?(?:exceeded|exhausted)|exceeded.{0,30}quota|" +
        "insufficient (?:credits|balance)|credit balance.{0,20}(?:low|exhausted)|usage limit (?:reached|exceeded)", RegexOption.IGNORE_CASE)
    if (failure.errorCode?.lowercase() in quotaCodes || failure.code == 402 ||
        ((failure.code == null || failure.code == 429) && quotaText.containsMatchIn(failure.message))) return FallbackFailureKind.QUOTA
    if (RetryPolicy.isSafetyScreeningUnavailable(failure.message, failure.code)) return FallbackFailureKind.TRANSIENT
    if (failure.retryable == false) return FallbackFailureKind.TERMINAL
    val transientCode = failure.code == null && failure.errorCode?.lowercase() in setOf(
        "rate_limit_exceeded", "rate_limit_error", "resource_exhausted", "overloaded_error", "unavailable", "deadline_exceeded")
    return if (transientCode || RetryPolicy.isRetryable(cause, failure.message, failure.code)) FallbackFailureKind.TRANSIENT else FallbackFailureKind.TERMINAL
}

/** Each destination uses its own credentials. Only explicitly configured routes can be attempted. */
class FallbackProvider(
    private val factory: (ProviderConfig) -> LlmProvider,
    private val resolve: suspend (FallbackTarget) -> ProviderConfig?,
    private val keyFor: suspend (ProviderConfig) -> String,
    private val destination: (ProviderConfig) -> String = { canonicalEndpoint(it.baseUrl) },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val stallTimeoutMs: Long = com.androidharness.app.agent.StreamRetrier.DEFAULT_STALL_TIMEOUT_MS,
    /** The live Settings value; read per attempt so a change applies on the next request. */
    private val currentStallTimeoutMs: (suspend () -> Long)? = null,
) : LlmProvider {
    private var primary: ProviderConfig? = null
    private var managedChanged = false
    override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String,
        messages: List<ChatMessage>, tools: List<ToolSchema>, optionsIn: RequestOptions): Flow<StreamEvent> = flow {
        // Meta reserves max output against TPM at request start; cap it so a
        // huge output setting cannot 429 or inflate reserved-token billing.
        val options = optionsIn.copy(
            maxOutputTokens = RetryPolicy.cappedOutputTokens(config.baseUrl, optionsIn.maxOutputTokens))
        val consent = coroutineContext[FallbackRun]
        if (consent == null) {
            factory(config).streamChat(config, apiKey, systemPrompt, messages, tools, options).collect { emit(it) }
            return@flow
        }
        var current = config
        val original = primary ?: config.also { primary = it }
        val tried = mutableSetOf(FallbackTarget(current.id, current.model), FallbackTarget(original.id, original.model))
        var attempts = 0
        // One group per turn keeps every retry and failover attempt together in the console.
        val debugGroup = options.debugGroup ?: java.util.UUID.randomUUID().toString()
        // Counts every send of this turn, including failover hops (attempts resets per provider).
        var debugAttempts = 0
        var lastFailure: StreamEvent.Failure? = null
        val initialPolicy = consent.policy()
        val approvedPrimary = consent.primary ?: original
        val rootDestination = destination(approvedPrimary)
        fun allowed(candidate: ProviderConfig, policy: FallbackPolicy): Boolean =
            if (policy.sameProviderOnly) candidate.id == approvedPrimary.id && destination(candidate) == rootDestination
            else (candidate.id == approvedPrimary.id && destination(candidate) == rootDestination) ||
                FallbackTarget(candidate.id, candidate.model) in policy.targets
        if (initialPolicy?.enabled == true && !allowed(current, initialPolicy)) {
            emit(StreamEvent.Failure("${current.name} is outside this chat's allowed fallback routes. Review Fallbacks or the subagent model.", retryable = false))
            return@flow
        }
        if (initialPolicy == null || !initialPolicy.enabled) {
            if (managedChanged && (current.id != original.id || current.model != original.model)) {
                emit(StreamEvent.Failure("Fallback routing changed. Review the model before continuing.", retryable = false))
                return@flow
            }
            val key = apiKey
            if (key.isBlank()) emit(StreamEvent.Failure("${current.name}: credentials are unavailable. Reconnect this provider.", retryable = false))
            else factory(current).streamChat(current, key, systemPrompt, messages, tools, options).collect { emit(it) }
            return@flow
        }
        while (true) {
            coroutineContext[TaskBudget]?.check()
            if (lastFailure != null && consent.policy()?.enabled != true) {
                emit(lastFailure.copy(retryable = false))
                return@flow
            }
            if (current.id != original.id || current.model != original.model) {
                val live = consent.policy()?.takeIf { it.enabled && it.valid() }
                if (live == null || FallbackTarget(current.id, current.model) !in live.targets ||
                    !allowed(current, live)) {
                    emit(StreamEvent.Failure("Fallback routing changed. Choose a model or resume after reviewing Fallbacks.", retryable = false))
                    return@flow
                }
            }
            var output = false
            var failure: StreamEvent.Failure? = null
            var cause: Throwable? = null
            val key = keyFor(current)
            if (key.isBlank()) {
                emit(StreamEvent.Failure("${current.name}: credentials are unavailable. Reconnect this provider.", retryable = false))
                return@flow
            }
            val beforeSend = consent.policy()?.takeIf { it.enabled && it.valid() }
            val selectedConnection = current.id == approvedPrimary.id && destination(current) == rootDestination
            if ((beforeSend == null && (!selectedConnection || lastFailure != null)) ||
                (beforeSend != null && !allowed(current, beforeSend))) {
                emit(StreamEvent.Failure("Fallback routing changed. Review Fallbacks before continuing.", retryable = false))
                return@flow
            }
            val timeout = if (com.androidharness.app.local.LocalModelCatalog.isLocal(current.id)) 600_000 else currentStallTimeoutMs?.invoke() ?: stallTimeoutMs
            // What this attempt actually asks the model to reason with, so the
            // stall guard's first-output window matches the work requested.
            val attemptThinking = ThinkingSpecs.resolvedForModel(current.model, options.thinking,
                ModelsDev.providerKeyFor(current.baseUrl)).level
            flow {
                factory(current).streamChat(current, key, systemPrompt, messages, tools,
                    options.copy(thinking = attemptThinking,
                        debugGroup = debugGroup, debugAttempt = ++debugAttempts))
                    .collect { emit(it) }
            }.flattenEvents().stallGuard(timeout, StreamRetrier.firstOutputWindow(timeout, attemptThinking, current)).catch { e ->
                when (e) {
                    is com.androidharness.app.agent.StreamStalledException ->
                        emit(StreamEvent.Failure(com.androidharness.app.agent.stalledMessage(e.silentMs)))
                    is CancellationException -> throw e
                    is com.androidharness.app.agent.TaskPaused -> throw e
                    else -> {
                        cause = e
                        emit(StreamEvent.Failure(e.message ?: "Provider request failed", code = (e as? ApiException)?.code,
                            errorCode = (e as? ApiException)?.errorCode))
                    }
                }
            }.takeWhile { event ->
                if (event is StreamEvent.Failure) { failure = event; false }
                else {
                    if (event.hasResponseOutput()) output = true
                    emit(event)
                    true
                }
            }.collect { }
            val failed = failure ?: return@flow
            lastFailure = failed
            val kind = fallbackFailureKind(failed, cause)
            if (output || kind == FallbackFailureKind.TERMINAL) {
                emit(failed.copy(retryable = false))
                return@flow
            }
            val policy = consent.policy()?.takeIf { it.enabled && it.valid() }
            if (policy == null) { emit(failed.copy(retryable = false)); return@flow }
            // Billing guard: risky failures (stall, 502/503/504, IO drop)
            // may already have been billed; one resend per provider, and a
            // hard total-send cap across hops so a 4-target chain cannot
            // resend a huge cold context dozens of times.
            val retryLimit = RetryPolicy.maxRetries(cause, failed.message, failed.code, policy.retries)
            if (RetryPolicy.billingRisk(cause, failed.message, failed.code) ==
                RetryPolicy.BillingRisk.POSSIBLE_DUPLICATE) {
                runCatching {
                    android.util.Log.w("RetryBilling",
                        "fallback possible-duplicate-bill provider=${current.name} model=${current.model} " +
                            "attempts=$attempts limit=$retryLimit sends=$debugAttempts code=${failed.code}")
                }
            }
            if (kind == FallbackFailureKind.TRANSIENT && attempts < retryLimit &&
                debugAttempts < RetryPolicy.MAX_TOTAL_SENDS) {
                attempts++
                val wait = if (RetryPolicy.isSafetyScreeningUnavailable(failed.message, failed.code)) RetryPolicy.safetyScreeningDelayMs(attempts) else RetryPolicy.delayMs(attempts)
                emit(StreamEvent.Retrying(attempts, wait, "${current.name}: ${failed.message.take(160)}"))
                sleep(wait)
                continue
            }
            val currentIndex = if (managedChanged) policy.targets.indexOf(FallbackTarget(current.id, current.model)) else -1
            var next: ProviderConfig? = null
            val skipped = mutableListOf<String>()
            for (target in policy.targets.drop(currentIndex + 1)) {
                if (target in tried) { skipped += "${target.model} already tried"; continue }
                val livePolicy = consent.policy()?.takeIf { it.enabled && it.valid() } ?: break
                if (target !in livePolicy.targets) { skipped += "${target.model} removed from policy"; continue }
                val candidate = resolve(target)
                if (candidate == null) { skipped += "${target.model} provider disabled or missing"; continue }
                if (!allowed(candidate, livePolicy)) { skipped += "${target.model} blocked by same-provider restriction"; continue }
                if (keyFor(candidate).isBlank()) { skipped += "${target.model} has no usable key"; continue }
                next = candidate
                break
            }
            val livePolicy = consent.policy()?.takeIf { it.enabled && it.valid() }
            if (next == null || livePolicy == null || FallbackTarget(next.id, next.model) !in livePolicy.targets ||
                !allowed(next, livePolicy)) {
                emit(failed.copy(message = "${current.name}: ${failed.message}\nNo allowed fallback model could continue. Review Fallbacks in the model picker.", retryable = false))
                return@flow
            }
            if (debugAttempts >= RetryPolicy.MAX_TOTAL_SENDS) {
                emit(failed.copy(message = "${current.name}: ${failed.message}\nStopped after " +
                    "${RetryPolicy.MAX_TOTAL_SENDS} sends to avoid duplicate billing on retries and fallback hops.",
                    retryable = false))
                return@flow
            }
            // Cost guard: a hop resends the whole context cold on the
            // destination, so switching to a much pricier model must never be
            // silent. WARN appends the warning to the switch notice, CONFIRM
            // asks first and fails closed without a handler, ALLOW is the
            // explicit opt-out.
            val assessment = FallbackCostGuard.assess(current, next,
                FallbackCostGuard.estimateInputTokens(systemPrompt, messages, tools))
            var costWarning = ""
            if (assessment.needsGuard) {
                runCatching {
                    android.util.Log.w("FallbackCost",
                        "expensive hop from=${current.name}/${current.model} to=${next.name}/${next.model} " +
                            "multiplier=${assessment.multiplier} extraUsd=${assessment.extraCostUsd} " +
                            "unknownDestination=${assessment.unknownDestinationPrice} mode=${livePolicy.expensiveFallback}")
                }
                when (livePolicy.expensiveFallback) {
                    ExpensiveFallbackMode.ALLOW -> Unit
                    ExpensiveFallbackMode.WARN -> costWarning = " · " + assessment.warningText()
                    ExpensiveFallbackMode.CONFIRM -> {
                        val approved = consent.confirmExpensive?.invoke(assessment) ?: false
                        if (!approved) {
                            emit(failed.copy(message = "${current.name}: ${failed.message}\n" +
                                assessment.warningText() + " Fallback to ${next.name} · ${next.model} was not " +
                                "confirmed, so nothing was sent to it. Review Fallbacks in the model picker, " +
                                "or set expensive fallbacks to Warn or Allow.", retryable = false))
                            return@flow
                        }
                        costWarning = " · " + assessment.warningText()
                    }
                }
            }
            runCatching {
                android.util.Log.w("RetryBilling",
                    "fallback hop cold-cache from=${current.name}/${current.model} to=${next.name}/${next.model} sends=$debugAttempts")
            }
            current = next
            managedChanged = true
            lastFailure = null
            tried += FallbackTarget(current.id, current.model)
            attempts = 0
            val reason = if (kind == FallbackFailureKind.QUOTA) "Quota exhausted" else "Temporary failure after retries"
            emit(StreamEvent.ProviderChanged(current, "$reason · switched to ${current.name} · ${current.model}$costWarning", persistSelection = false))
        }
    }
}

private fun Flow<StreamEvent>.flattenEvents(): Flow<StreamEvent> = transform { event ->
    suspend fun send(value: StreamEvent) {
        if (value is StreamEvent.Batch) value.events.forEach { send(it) } else emit(value)
    }
    send(event)
}

internal fun StreamEvent.hasResponseOutput(): Boolean = when (this) {
    is StreamEvent.TextDelta -> text.isNotEmpty()
    is StreamEvent.ThinkingDelta -> text.isNotEmpty()
    is StreamEvent.ToolCallDelta, is StreamEvent.ToolCallReady, is StreamEvent.ToolCallBatch,
    is StreamEvent.Usage, is StreamEvent.Done -> true
    is StreamEvent.Batch -> events.any { it.hasResponseOutput() }
    else -> false
}

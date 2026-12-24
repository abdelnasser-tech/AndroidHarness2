package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile

/**
 * Saved-key selection with cache-locality stickiness.
 *
 * Non-Meta rotating pools: a sticky scope of provider + endpoint + wire
 * + model + routing class + session identity always starts on the same
 * key, so retries and later turns of one session keep whatever
 * key-scoped prompt cache the first turn warmed instead of round-robining
 * onto a cold key every request. A new scope is assigned by a stable
 * hash of the scope, which spreads distinct sessions/classes/models
 * across the pool without any cursor state. When an attempt succeeds,
 * including after failover to another key, that key id is learned as
 * the scope's last-successful key and persisted in [CacheStateStore],
 * so the next request, and the next process, start there directly.
 * Only the key id is persisted; the scope is hashed before storage, so
 * no session id or key value is ever written.
 *
 * Rotation off keeps the old contract for non-Meta pools: start at the
 * first enabled key, fail over on rejection, learn nothing. Meta is the
 * exception in every pool shape (rotation on or off, one key or many):
 * rotation is suppressed to protect prompt-cache locality, an unknown
 * scope starts at the first key, failover still tries the rest, and the
 * successful key is learned per scope without a TTL. Learning with a
 * single key matters: adding a second key later, or toggling rotation,
 * must not move an existing session off the key that warmed its cache.
 *
 * Recovery is bounded and stops as soon as any answer/tool output exists.
 */
class RotatingKeyProvider(
    private val delegate: LlmProvider,
    private val poolFor: suspend (ProviderConfig) -> ProviderKeyPool?,
) : LlmProvider {
    override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String, messages: List<ChatMessage>,
        tools: List<ToolSchema>, options: RequestOptions): Flow<StreamEvent> = flow {
        val pool = poolFor(config)
        if (pool == null) {
            delegate.streamChat(config, apiKey, systemPrompt, messages, tools, options).collect { emit(it) }
            return@flow
        }
        val allEnabled = pool.keys.filter { it.enabled }
        val enabled = if (options.pinnedKeyId != null) allEnabled.filter { it.id == options.pinnedKeyId } else allEnabled
        if (options.pinnedKeyId != null && enabled.isEmpty()) {
            emit(StreamEvent.Failure("The saved API key used by the stalled request is no longer enabled, so the exact retry cannot run.", retryable = false))
            return@flow
        }
        if (enabled.isEmpty()) {
            if (pool.keys.isNotEmpty()) emit(StreamEvent.Failure("Enable an API key in provider controls before using this connection.", retryable = false))
            else delegate.streamChat(config, config.effectiveApiKey(null), systemPrompt, messages, tools, options).collect { emit(it) }
            return@flow
        }
        if (pool.rotate && enabled.size > 1 &&
            (PromptCachePolicy.isMeta(config.baseUrl) ||
                PromptCachePolicy.isMetaMessages(config.baseUrl))) {
            // Cache isolation scope per key/team is undocumented at Meta;
            // rotating keys may split the prompt cache. Never disable
            // rotation silently, just make the risk visible in logcat.
            runCatching {
                android.util.Log.w(
                    "HarnessCache",
                    "meta key rotation suppressed with ${enabled.size} enabled keys to protect prompt cache; failover still active",
                )
            }
        }
        // Learn even with a single enabled key, so adding a second key
        // later does not move existing sessions off the key that warmed
        // their cache.
        val meta = PromptCachePolicy.isMeta(config.baseUrl) ||
            PromptCachePolicy.isMetaMessages(config.baseUrl)
        val sticky = pool.rotate && !meta
        val scope = if (sticky) stickyScope(config, systemPrompt, options) else null
        // Meta: no rotation. The successful key is learned per session
        // scope without a TTL so a failover-warmed account scope is not
        // abandoned after 6h or a restart, which would send the exact
        // prefix cold on slot 0. Per-scope learning also stops one chat's
        // failover key from moving another chat off its own warm key.
        // The old provider-wide learned key is a one-time fallback only.
        val metaScope = if (meta)
            "metakey|" + sha256Hex(listOf(
                config.id, canonicalEndpoint(config.baseUrl), config.type.name,
                config.model, PromptCachePolicy.routingClass(options),
                PromptCachePolicy.effectiveSessionKey(options, systemPrompt, config.model),
            ).joinToString("\u0000")) else null
        val legacyMetaScope = if (metaScope != null)
            "metakey|" + sha256Hex(config.id + "\u0000" + canonicalEndpoint(config.baseUrl)) else null
        val start = when {
            scope != null -> stickyStart(scope, enabled)
            metaScope != null -> enabled.indexOfFirst {
                it.id == CacheStateStore.get(metaScope)
            }.takeIf { it >= 0 } ?: enabled.indexOfFirst {
                it.id == legacyMetaScope?.let { CacheStateStore.get(it) }
            }.takeIf { it >= 0 } ?: 0
            else -> 0
        }
        // One group per turn keeps every rotated attempt together in the debug console.
        val debugGroup = options.debugGroup ?: java.util.UUID.randomUUID().toString()
        val attemptCount = if (options.disableKeyFailover || options.pinnedKeyId != null) 1 else enabled.size
        for (attempt in 0 until attemptCount) {
            val slot = if (options.pinnedKeyId != null) allEnabled.indexOfFirst { it.id == options.pinnedKeyId }.coerceAtLeast(0)
                else (start + attempt) % enabled.size
            val key = if (options.pinnedKeyId != null) enabled.single() else enabled[slot]
            emit(StreamEvent.KeySelected(key.id, slot))
            val attemptOptions = options.copy(debugGroup = debugGroup, debugAttempt = attempt + 1,
                debugKeySlot = slot)
            var output = false
            var failure: StreamEvent.Failure? = null
            // Stamp usage with the key that actually served it, so keepalive
            // reuses the successful failover key, not the rejected starter.
            fun annotate(event: StreamEvent): StreamEvent = when (event) {
                is StreamEvent.Usage -> event.copy(keyId = key.id, keySlot = slot)
                is StreamEvent.Batch -> StreamEvent.Batch(event.events.map(::annotate))
                else -> event
            }
            try {
                delegate.streamChat(config, key.value, systemPrompt, messages, tools, attemptOptions)
                    .takeWhile { event ->
                        val batch = event.flattened()
                        val failedAt = batch.indexOfFirst { it is StreamEvent.Failure }
                        if (failedAt >= 0) {
                            val before = batch.take(failedAt)
                            if (before.isNotEmpty()) {
                                val prefix = if (before.size == 1) before.single() else StreamEvent.Batch(before)
                                if (prefix.hasResponseOutput()) output = true
                                emit(annotate(prefix))
                            }
                            failure = batch[failedAt] as StreamEvent.Failure
                            false
                        } else true
                    }.collect { event ->
                        if (event.hasResponseOutput()) output = true
                        emit(annotate(event))
                    }
            } catch (e: CancellationException) { throw e }
            catch (e: ApiException) { failure = StreamEvent.Failure(e.message.orEmpty(), e.code, e.errorCode) }
            val rejected = failure
            if (rejected == null) {
                // Clean completion: learn this key for the sticky scope
                // and as the provider's last-successful key, persisted.
                // Failover success is learned exactly the same way, so a
                // rejected starter is not retried first next turn.
                if (scope != null) learnSticky(scope, config, key.id)
                if (metaScope != null) CacheStateStore.put(metaScope, key.id)
                return@flow
            }
            // A policy block must never rotate: resending the identical
            // filtered payload under another saved key bills it again
            // and repeated violations restrict keys (403 user_blocked).
            val policyBlock = PolicyBlock.isBlock(rejected)
            val canRotate = !policyBlock && (rejected.code in setOf(401, 402, 403, 429) ||
                rejected.errorCode?.lowercase() in setOf("rate_limit_exceeded", "rate_limit_error", "insufficient_quota", "quota_exceeded", "resource_exhausted", "credit_balance_too_low"))
            if (output || !canRotate || attempt == attemptCount - 1) {
                var message = rejected.message
                pool.keys.forEach { if (it.value.isNotEmpty()) message = message.replace(it.value, "[redacted]") }
                val surfaced = rejected.copy(message = message)
                emit(if (PolicyBlock.isUserBlocked(surfaced)) PolicyBlock.userBlockedFailure(surfaced)
                    else if (policyBlock) surfaced.copy(retryable = false)
                    else surfaced)
                return@flow
            }
            emit(StreamEvent.Retrying(attempt + 1, 0, "Trying another saved API key after a provider rejection or limit."))
        }
    }

    companion object {
        @Volatile var pools: suspend (ProviderConfig) -> ProviderKeyPool? = { null }

        /**
         * Sticky scope identity, hashed before it touches storage:
         * provider, canonical endpoint, wire, model, routing class, and
         * the effective session identity (the caller's session id, or
         * the stable derived identity when none was supplied). A warm
         * aside pins routing class to main, so it shares the main
         * scope and key; a cold one-off class gets its own scope.
         */
        internal fun stickyScope(config: ProviderConfig, systemPrompt: String, options: RequestOptions): String {
            val session = PromptCachePolicy.effectiveSessionKey(options, systemPrompt, config.model)
            val raw = listOf(
                config.id, canonicalEndpoint(config.baseUrl), config.type.name,
                config.model, PromptCachePolicy.routingClass(options), session,
            ).joinToString("\u0000")
            return "sticky|" + sha256Hex(raw)
        }

        private fun providerScope(providerId: String, baseUrl: String?): String =
            "lastkey|" + sha256Hex(providerId + "\u0000" + canonicalEndpoint(baseUrl.orEmpty()))

        private fun sha256Hex(value: String): String =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        /**
         * Start slot for a sticky scope: the persisted last-successful
         * key id when it is still enabled, otherwise a stable hash
         * assignment of the scope across the enabled keys. No cursor is
         * read or advanced, so retries of one scope always agree.
         */
        internal fun stickyStart(scope: String, enabled: List<ProviderApiKey>): Int {
            val learnedId = CacheStateStore.get(scope)
            val learnedSlot = enabled.indexOfFirst { it.id == learnedId }
            if (learnedSlot >= 0) return learnedSlot
            val hash = scope.substringAfter('|').take(8).toLongOrNull(16) ?: 0L
            return Math.floorMod(hash, enabled.size.toLong()).toInt()
        }

        internal fun learnSticky(scope: String, config: ProviderConfig, keyId: String) {
            CacheStateStore.put(scope, keyId)
            CacheStateStore.put(providerScope(config.id, config.baseUrl), keyId)
        }

        /** Test-only: forget every sticky assignment and last-successful key. */
        internal fun clearStickyForTest() {
            CacheStateStore.removePrefix("sticky|")
            CacheStateStore.removePrefix("lastkey|")
            CacheStateStore.removePrefix("metakey|")
        }

        /**
         * Candidate order for catalog refresh and other one-off key
         * probes. No cursor exists any more: repeated calls return the
         * same order, so a refresh can never burn a rotation turn or
         * move a session's sticky key. The provider's persisted
         * last-successful key leads when still enabled, the rest follow
         * in saved order as auth failover. Meta and rotation-off pools
         * keep saved order exactly.
         */
        fun orderedKeys(providerId: String, pool: ProviderKeyPool, baseUrl: String? = null): List<ProviderApiKey> {
            val enabled = pool.keys.filter { it.enabled }
            if (enabled.size <= 1 || !pool.rotate) return enabled
            if (baseUrl != null && MetaCacheOrigin.rotationSuppressed(baseUrl, enabled.size)) return enabled
            val learnedId = CacheStateStore.get(providerScope(providerId, baseUrl))
            val learned = enabled.firstOrNull { it.id == learnedId } ?: return enabled
            return listOf(learned) + enabled.filter { it.id != learned.id }
        }

        fun wrap(config: ProviderConfig, provider: LlmProvider): LlmProvider =
            if (!ProviderHeaders.editable(config)) provider
            else RotatingKeyProvider(provider, { pools(it) })
    }
}

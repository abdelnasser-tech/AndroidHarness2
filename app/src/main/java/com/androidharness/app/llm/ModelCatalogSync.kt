package com.androidharness.app.llm

import kotlinx.serialization.Serializable

/**
 * Persisted per-provider catalog sync state. No credentials, only timing
 * and the last error message, so the Providers screen can show freshness
 * and failures without refetching.
 */
@Serializable
data class CatalogSyncState(
    val lastSuccessEpochMs: Long? = null,
    val lastAttemptEpochMs: Long? = null,
    val lastError: String? = null,
    val consecutiveFailures: Int = 0,
    /** Epoch ms before which automatic refresh must not retry (backoff / 429). */
    val backoffUntilEpochMs: Long? = null,
)

/**
 * Pure merge and staleness policy behind provider model auto-refresh.
 *
 * Rules:
 * - New models in a listing are added automatically and visible. They get a
 *   first-seen stamp only when a previous catalog existed, so a first fetch
 *   does not badge every model as new.
 * - Existing models keep their previous relative order and first-seen stamp;
 *   fresh listing metadata wins, user-side note/display name survive when
 *   the listing does not report them.
 * - Removed models are never silently deleted. Bound models (selected,
 *   functional, fallback, planning/execution, subagent, prompt-improve)
 *   stay marked unavailable indefinitely. Unbound removed models stay
 *   marked unavailable for [UNBOUND_UNAVAILABLE_RETENTION_MS], then prune.
 * - A model that reappears clears its unavailable marks.
 * - Empty listings never reach this merge; the caller treats them as a
 *   fetch failure and keeps the last known catalog.
 */
object ModelCatalogSync {
    const val UNBOUND_UNAVAILABLE_RETENTION_MS = 30L * 24 * 60 * 60 * 1000
    val INTERVAL_CHOICES_HOURS = listOf(1, 6, 12, 24)
    const val DEFAULT_INTERVAL_HOURS = 6

    fun merge(
        previous: List<ModelEntry>,
        fetched: List<ModelEntry>,
        boundModelIds: Set<String>,
        nowEpochMs: Long,
    ): List<ModelEntry> {
        val fetchedById = LinkedHashMap<String, ModelEntry>()
        for (entry in fetched) {
            if (entry.id.isBlank()) continue
            val existing = fetchedById[entry.id]
            fetchedById[entry.id] = if (existing == null) entry else existing.copy(
                reasoning = existing.reasoning ?: entry.reasoning,
                contextTokens = existing.contextTokens ?: entry.contextTokens,
                note = existing.note ?: entry.note,
                displayName = existing.displayName ?: entry.displayName,
                reasoningEfforts = existing.reasoningEfforts ?: entry.reasoningEfforts,
                defaultReasoningEffort = existing.defaultReasoningEffort ?: entry.defaultReasoningEffort,
                tools = existing.tools ?: entry.tools,
                imageInput = existing.imageInput ?: entry.imageInput,
            )
        }
        val previousById = previous.distinctBy { it.id }.associateBy { it.id }
        val hadCatalog = previousById.isNotEmpty()
        val merged = mutableListOf<ModelEntry>()
        // Existing entries first, in their previous order.
        for (old in previous.distinctBy { it.id }) {
            val fresh = fetchedById[old.id]
            if (fresh != null) {
                merged += fresh.copy(
                    custom = old.custom,
                    note = fresh.note ?: old.note,
                    displayName = fresh.displayName ?: old.displayName,
                    unavailable = false,
                    firstSeenAtEpochMs = old.firstSeenAtEpochMs,
                    unavailableSinceEpochMs = null,
                )
            } else {
                val since = old.unavailableSinceEpochMs ?: nowEpochMs
                val bound = old.id in boundModelIds
                if (bound || nowEpochMs - since < UNBOUND_UNAVAILABLE_RETENTION_MS) {
                    merged += old.copy(unavailable = true, unavailableSinceEpochMs = since)
                }
            }
        }
        // Brand-new models appended in listing order, visible immediately.
        for ((id, fresh) in fetchedById) {
            if (id !in previousById) {
                merged += fresh.copy(
                    unavailable = false,
                    firstSeenAtEpochMs = if (hadCatalog) nowEpochMs else null,
                    unavailableSinceEpochMs = null,
                )
            }
        }
        return merged
    }

    /** Automatic refresh is due when never refreshed or older than the interval. */
    fun isStale(state: CatalogSyncState?, nowEpochMs: Long, intervalHours: Int): Boolean {
        val last = state?.lastSuccessEpochMs ?: return true
        return nowEpochMs - last >= intervalHours.coerceIn(1, 24) * 60L * 60 * 1000
    }

    fun inBackoff(state: CatalogSyncState?, nowEpochMs: Long): Boolean =
        state?.backoffUntilEpochMs?.let { nowEpochMs < it } == true

    /**
     * Backoff after a failed automatic refresh: 15 minutes doubling per
     * consecutive failure, capped at 6 hours. A 429 starts at 1 hour.
     */
    fun backoffMs(consecutiveFailures: Int, status: Int?): Long {
        val baseMinutes = if (status == 429) 60L else 15L
        val shift = (consecutiveFailures - 1).coerceIn(0, 5)
        return minOf(baseMinutes shl shift, 6L * 60) * 60 * 1000
    }

    fun onSuccess(state: CatalogSyncState?, nowEpochMs: Long): CatalogSyncState =
        CatalogSyncState(
            lastSuccessEpochMs = nowEpochMs,
            lastAttemptEpochMs = nowEpochMs,
            lastError = null,
            consecutiveFailures = 0,
            backoffUntilEpochMs = null,
        )

    fun onFailure(state: CatalogSyncState?, nowEpochMs: Long, message: String, status: Int?): CatalogSyncState {
        val failures = (state?.consecutiveFailures ?: 0) + 1
        return CatalogSyncState(
            lastSuccessEpochMs = state?.lastSuccessEpochMs,
            lastAttemptEpochMs = nowEpochMs,
            lastError = message,
            consecutiveFailures = failures,
            backoffUntilEpochMs = nowEpochMs + backoffMs(failures, status),
        )
    }
}

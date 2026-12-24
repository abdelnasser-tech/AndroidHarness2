package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role

/**
 * Keeps the model-facing history small without lying that the user said the
 * summary. Old tool dumps are truncated in the *working* copy only; the DB
 * still holds the full output for the UI.
 */
object ContextHygiene {

    /** Most recent tool results stay verbatim so the model can still act on them. */
    const val RECENT_FULL_TOOLS = 6

    const val STALE_TOOL_CHARS = 4_000

    /**
     * Recent shown pictures Chat re-attaches to a new user message.
     * This is an attachment choice, not an eviction quota: images
     * already in history are kept until real pressure (see
     * [ImagePressure]), because evicting one rewrites the prefix from
     * that image on and re-bills the whole suffix uncached, while a
     * kept image mostly re-bills at the cached rate. On device one
     * scheduled turn-boundary batch re-billed about 188k tokens.
     */
    const val MAX_CONTEXT_IMAGES = 2

    /**
     * Real pressure under which older images may evict, oldest first,
     * in one deterministic batch. The provider image-count cap is the
     * only cap that applies mid-turn, because the provider would
     * reject that request. Base64-char and heap caps are AH2 policy,
     * not provider limits, so they defer to the folded tail after
     * compaction instead of rewriting early history
     * and re-billing the suffix during a screenshot-heavy turn. No
     * pressure, no eviction: count, bytes, and age alone never
     * schedule a batch below the provider count cap.
     */
    data class ImagePressure(
        /** Provider image-count ceiling for the whole request, exempt images included. */
        val hardMaxImages: Int = Int.MAX_VALUE,
        /** Provider or request-size ceiling on total image base64 chars. */
        val hardMaxImageChars: Long = Long.MAX_VALUE,
        /** AH2 policy ceiling on total image base64 chars; fold-only. */
        val policyMaxImageChars: Long = Long.MAX_VALUE,
        /** Heap-retention ceiling; fold-only. */
        val softMaxImageChars: Long = Long.MAX_VALUE,
        /** Older images to drop for context relief when compaction cannot fold. */
        val relieveImages: Int = 0,
        /**
         * Live heap-signal ceiling, fold-only. Separate from the
         * provider count cap so a restart replay can skip it: reopening a long chat
         * resolves every image into the heap and trips trim callbacks
         * on cold start, and letting that signal batch-evict on the
         * first request rewrites history the provider may still hold
         * cached. Maximum cache wins over heap tidiness; only a
         * compaction fold or a hard limit below may rewrite history.
         */
        val heapMaxImageChars: Long = Long.MAX_VALUE,
        /**
         * First request after process restart, replaying the persisted
         * eviction boundary: soft and heap caps do not fire, so the
         * request is the last-sent prefix plus appends. Provider hard
         * caps, an explicit zero budget, and context relief still
         * enforce, because the provider would reject the request.
         */
        val restartReplay: Boolean = false,
        /**
         * Policy hygiene may rewrite history only when true. The
         * caller sets this on the folded tail after compaction, where
         * the prefix is already cold, never at a turn boundary: on
         * device a turn-boundary policy batch rebilled about 324k
         * tokens even though the request fit provider limits.
         * Maximum cache is the tradeoff rule. Policy convenience,
         * heap tidiness, char budgets, and hygiene schedules lose;
         * only provider hard rejection limits, model context or
         * request-size limits, explicit user image-off budget, or
         * imminent OOM prevention may rewrite a warm prefix.
         */
        val policyEvictionAllowed: Boolean = false,
        /** A compaction fold is available to absorb deferred policy pressure. */
        val compactionFoldAvailable: Boolean = false,
        /**
         * Provider already rejected this request for image count, so
         * the frozen exemption (newest photo message, fresh tool
         * batch) no longer protects its images: a single message or
         * batch over the cap otherwise evicts nothing, the retry is
         * byte-identical, and the turn falls through to stripping
         * every image. Oldest first still applies, so exempt images
         * at the tail are reached only when the older pool cannot
         * satisfy the cap. Rejection path only; proactive hygiene
         * never sets this.
         */
        val evictExemptImages: Boolean = false,
    ) {
        companion object { val NONE = ImagePressure() }
    }

    /** Exact image-eviction trigger and counts for cache diagnostics. */
    data class ImageEvictionReport(
        val trigger: String?,
        val capValue: Long,
        val presentCountBefore: Int,
        val presentCountAfter: Int,
        val presentCharsBefore: Long,
        val presentCharsAfter: Long,
        val evictedCount: Int,
        val boundaryIndex: Int?,
        val deferredTriggers: List<String>,
        val forced: Boolean,
        val compactionFoldAvailable: Boolean,
    ) {
        /** Bounded numeric firstDiff component; no message content. */
        fun labelComponent(): String? {
            if (trigger == null || evictedCount <= 0) return null
            return "imageEvict($trigger,$capValue,$presentCountBefore,$presentCountAfter," +
                "$presentCharsBefore,$presentCharsAfter,$evictedCount," +
                "${boundaryIndex ?: -1},${if (compactionFoldAvailable) 1 else 0})"
        }
    }

    /**
     * Cache-prefix stability, high/low water. Truncation and image
     * eviction rewrite deep history, and every byte after the rewrite
     * misses the provider prompt cache, so neither may slide one message
     * at a time. Stale tool output is only shrunk once its excess chars
     * (chars beyond [STALE_TOOL_CHARS] per result) pass the high water
     * mark, and one batch then shrinks the oldest results until the
     * remaining excess is back near the low water mark. The batch
     * boundary is quantized to whole high-minus-low spans of cumulative
     * excess, so between crossings the model-facing history is
     * append-only and byte-identical, and the same boundary is derived
     * from a DB reload as from the already-shrunk working copy: a
     * truncated result carries its original length in its marker, and an
     * evicted image carries its base64 length on its ref stamp.
     * Warm passes count present excess only ([presentExcessChars]):
     * marker excess is already-removed chars, and letting it reopen
     * the hard-ceiling gate slid the boundary into aging results
     * near the tail every few rounds in long chats. The
     * marker-inclusive total still drives the fold batch, where the
     * prefix is cold. Tradeoff: up to the hard ceiling of present
     * stale excess stays in context between folds, bounded so
     * context cannot grow without limit, and compaction still
     * bounds the total.
     */
    const val STALE_HIGH_WATER_CHARS = 120_000L
    const val STALE_LOW_WATER_CHARS = 40_000L

    /**
     * Context-scaled stale thresholds. The fixed 120k/40k pair is only
     * about 30k tokens: in a 1M-token chat a few large shell dumps age
     * out of the recent window and cross an 80k-char span every couple
     * of rounds, so batches fired twice in three requests on device
     * (Req9 and Req11) and each rewrite discarded most of the warm
     * history. Scale the high water mark with the window instead:
     * about 0.6 chars per context token (600k chars, roughly 150k
     * tokens, at 1M), floored at the legacy pair for small or unknown
     * windows and capped so a huge window still bounds stale output.
     * The low mark is a third of high, so one batch removes about
     * 400k chars at 1M and the next cannot fire until that much new
     * stale excess has actually accumulated. Compaction at the ratio
     * threshold normally folds the chat before hygiene needs to run
     * at all on large windows, which is the cache-cheapest outcome.
     */
    fun staleHighWaterChars(contextTokens: Int): Long =
        if (contextTokens <= 0) STALE_HIGH_WATER_CHARS
        else (contextTokens.toLong() * 3 / 5).coerceIn(STALE_HIGH_WATER_CHARS, 800_000L)

    fun staleLowWaterChars(contextTokens: Int): Long =
        staleHighWaterChars(contextTokens) / 3

    /**
     * Warm hard ceiling as a multiple of the high water mark, over
     * present stale excess only. Below it no warm pass truncates:
     * the batch waits for a compaction fold instead of rewriting
     * the prefix the current turn is actively reusing. Past it the
     * quantized batch still runs so present stale output stays
     * bounded even when no fold comes.
     */
    const val STALE_HARD_WATER_MULTIPLE = 3L

    private val TRUNCATED_MARKER = Regex("""\[truncated (\d+) chars of tool output\.""")

    /**
     * Excess chars a stale tool result contributes, recovered from the
     * truncation marker when the working copy was already shrunk, so the
     * boundary math sees the same total as a DB reload of the full text.
     * Fold quota only: on a warm pass this cumulative-ever total must
     * not reopen the hard-ceiling gate (see [presentExcessChars]).
     */
    internal fun staleExcessChars(message: ChatMessage, maxChars: Int = STALE_TOOL_CHARS): Long {
        if (message.text.length > maxChars) return (message.text.length - maxChars).toLong()
        val marker = TRUNCATED_MARKER.find(message.text) ?: return 0L
        // Only our own marker counts: it sits in a result already shrunk
        // to about maxChars and names this message's tool call.
        val callId = message.toolCallId
        if (callId != null &&
            !message.text.contains("tool_call_id=${kotlinx.serialization.json.JsonPrimitive(callId)}")) return 0L
        return marker.groupValues[1].toLongOrNull()?.coerceAtLeast(0) ?: 0L
    }

    /**
     * Excess chars a stale tool result still occupies in this request:
     * chars beyond [maxChars] in the text actually sent. An
     * already-truncated result contributes zero however large its
     * marker, because those chars left the context when it was
     * shrunk. The warm hard-ceiling gate and quota use this, so a
     * long chat whose cumulative removed output exceeds the ceiling
     * does not keep truncating aging results near the tail; only
     * present pressure past the ceiling, or a compaction fold,
     * rewrites sent history. Replay makes the DB reload present the
     * same truncated bytes, so this total matches the working copy.
     */
    internal fun presentExcessChars(message: ChatMessage, maxChars: Int = STALE_TOOL_CHARS): Long {
        // Already shrunk by us: never re-truncate sent bytes, even
        // when a very long call id pushed the marker form a few
        // chars past the cap. Re-truncating would also shrink the
        // marker count truncatedToolKeys recovers the original
        // length from, breaking replay identity.
        if (hasOwnTruncationMarker(message)) return 0L
        return (message.text.length - maxChars).coerceAtLeast(0).toLong()
    }

    /** True when [message] already carries this object's truncation marker naming its call. */
    private fun hasOwnTruncationMarker(message: ChatMessage): Boolean {
        if (!TRUNCATED_MARKER.containsMatchIn(message.text)) return false
        val callId = message.toolCallId ?: return true
        return message.text.contains(
            "tool_call_id=${kotlinx.serialization.json.JsonPrimitive(callId)}")
    }

    /**
     * Cumulative amount one batch must remove, quantized so the boundary
     * only moves when [total] crosses high + k * (high - low). Removing
     * this much leaves the remainder in (low, high]. Zero at or below
     * the high water mark: no shrink, no rewrite.
     */
    internal fun batchRemoval(total: Long, high: Long, low: Long): Long {
        if (total <= high) return 0L
        val span = (high - low).coerceAtLeast(1)
        return span * ((total - high - 1) / span + 1)
    }

    fun shrinkToolResults(
        rawHistory: List<ChatMessage>,
        recentFull: Int = RECENT_FULL_TOOLS,
        maxChars: Int = STALE_TOOL_CHARS,
        maxImages: Int = Int.MAX_VALUE,
        deferImageEviction: Boolean = false,
        imagePressure: ImagePressure = ImagePressure.NONE,
        replayEvictedKeys: Set<String> = emptySet(),
        contextTokens: Int = 0,
        deferToolTruncation: Boolean = false,
        replayTruncatedKeys: Set<String> = emptySet(),
    ): List<ChatMessage> = shrinkToolResultsWithReport(
        rawHistory, recentFull, maxChars, maxImages, deferImageEviction,
        imagePressure, replayEvictedKeys, contextTokens, deferToolTruncation,
        replayTruncatedKeys,
    ).first

    fun shrinkToolResultsWithReport(
        rawHistory: List<ChatMessage>,
        recentFull: Int = RECENT_FULL_TOOLS,
        maxChars: Int = STALE_TOOL_CHARS,
        /**
         * Explicit older-image cap. The default keeps every older
         * image; zero is the images-off budget and evicts the older
         * pool immediately. Callers pass real pressure through
         * [imagePressure] instead of a standing quota.
         */
        maxImages: Int = Int.MAX_VALUE,
        /**
         * True for rounds after the first in a turn: char, heap, and
         * soft pressure defer to the turn boundary or compaction so a
         * batch never rewrites early history mid-turn. The provider
         * image-count cap and an explicit zero budget still evict
         * immediately.
         */
        deferImageEviction: Boolean = false,
        imagePressure: ImagePressure = ImagePressure.NONE,
        /**
         * Hashed keys ([evictedImageKeys]) of images the last sent
         * request had already evicted, persisted beside the prefix
         * snapshot. Stamps are working-copy only and a DB reload
         * resolves every image again, so without replay the boundary
         * is re-derived from whatever caps happen to apply: policy
         * eviction is fold-only, so on an ordinary next turn no cap
         * re-evicts and the image resurrects in-process, rewriting
         * early history; on cold start a heap signal evicts deeper
         * instead. Replay re-stamps exactly that set first, every
         * turn; hard caps may still batch further, oldest first.
         */
        replayEvictedKeys: Set<String> = emptySet(),
        /** Model context window in tokens, 0 when unknown. Scales stale thresholds. */
        contextTokens: Int = 0,
        /**
         * Legacy mid-turn hint. Stale truncation is fold-only below
         * the hard ceiling at every boundary, turn start included,
         * because maximum cache wins over hygiene schedules.
         */
        deferToolTruncation: Boolean = false,
        /**
         * Hashed keys ([truncatedToolKeys]) of tool results the last
         * sent request had already truncated, persisted beside the
         * prefix snapshot. Truncation is working-copy only and a DB
         * reload restores the full output, while the batch gate is
         * fold-only below the hard ceiling: without replay the next
         * turn (or restart) resurrects the full dump at its old index
         * and rewrites every byte behind it (device: history changed
         * at msg[8](TOOL), tail distance 172, on the restart request).
         * Replay re-truncates exactly that set first; the batch math
         * then sees the same marker excess it saw on the fold.
         */
        replayTruncatedKeys: Set<String> = emptySet(),
    ): Pair<List<ChatMessage>, ImageEvictionReport> {
        // Working bytes must equal DB bytes: a tool result longer than
        // the storage cap is clamped in the DB, so clamp it here too,
        // before its first send, instead of letting the reload differ
        // from what the model already saw. Idempotent on DB text.
        val clampedRaw = rawHistory.map { message ->
            if (message.role != Role.TOOL) message
            else message.copy(text = com.androidharness.app.data.clampForStorage(message.text))
        }
        // Replay the persisted truncation boundary before any batch
        // math, mirroring the image-eviction replay below. Only the
        // default cap replays: a caller asking for a different cap
        // (the image-count retry passes Int.MAX_VALUE) must not get
        // bytes truncated to a cap it did not ask for.
        val clamped = if (replayTruncatedKeys.isEmpty() || maxChars != STALE_TOOL_CHARS) {
            clampedRaw
        } else {
            // Content keys ("c" + 16 hex) supersede legacy occurrence
            // keys when present: after slicing renumbers occurrences,
            // a retained full result can alias a summarized result's
            // legacy key (same base, same length) and over-truncate.
            // Legacy-only sets from older builds still replay as before.
            val hasContentKeys = replayTruncatedKeys.any {
                it.length == 17 && it.startsWith("c")
            }
            val occurrences = HashMap<String, Int>()
            clampedRaw.map { message ->
                if (message.role != Role.TOOL || message.ephemeral) return@map message
                val base = truncationKeyBase(message)
                val occurrence = occurrences.getOrDefault(base, 0)
                occurrences[base] = occurrence + 1
                if (message.text.length <= maxChars) message
                else {
                    val truncated = truncate(message.text, maxChars, message.toolCallId)
                    // Legacy occurrence key, or the occurrence-free
                    // content key: a folded/sliced history renumbers
                    // occurrences of a recycled or null call id, so
                    // the occurrence key alone misses exactly the
                    // retained-tail results replay exists to protect
                    // (device history changed at msg[399](TOOL) on the
                    // restart request) and the full dump resurrects.
                    if ((!hasContentKeys &&
                            truncationKey(message, occurrence, message.text.length) in
                            replayTruncatedKeys) ||
                        truncationContentKey(message, truncated, message.text.length) in
                            replayTruncatedKeys
                    ) message.copy(text = truncated) else message
                }
            }
        }
        // Replay the persisted eviction boundary before any cap math:
        // drop the resolved bytes of exactly the refs the last sent
        // request had evicted and stamp them with their lengths, so
        // the pool totals below match the working copy that sent it.
        // Only aligned messages replay (every ref resolved, data in
        // ref order); a message with unresolved refs falls back to
        // cap re-derivation rather than guessing the alignment.
        var replayedEvictions = 0
        var replayedChars = 0L
        var replayBoundary: Int? = null
        val history = if (replayEvictedKeys.isEmpty()) clamped else {
            val occurrences = HashMap<String, Int>()
            clamped.mapIndexed { messageIndex, message ->
                if (message.ephemeral || message.images.isEmpty()) return@mapIndexed message
                val forced = message.images.indices.filter { refIndex ->
                    val ref = message.images[refIndex]
                    val base = evictionKeyBase(ref)
                    val occurrence = occurrences.getOrDefault(base, 0)
                    occurrences[base] = occurrence + 1
                    evictionKey(ref, occurrence) in replayEvictedKeys
                }
                // Eviction is oldest first, so a replayed set is a
                // prefix of a message's refs; anything else is not a
                // boundary this code produced and is left to the caps.
                if (forced.isEmpty() || forced != message.images.indices.take(forced.size) ||
                    message.imageData.size != message.images.size) message
                else {
                    replayedEvictions += forced.size
                    replayedChars += forced.sumOf {
                        message.imageData[it].base64.length.toLong()
                    }
                    if (replayBoundary == null) replayBoundary = messageIndex
                    message.copy(
                    images = message.images.mapIndexed { refIndex, ref ->
                        if (refIndex in forced) ref.copy(
                            evictedBase64Chars =
                                message.imageData[refIndex].base64.length)
                        else ref
                    },
                    imageData = message.imageData.filterIndexed { index, _ ->
                        index !in forced
                    },
                    )
                }
            }
        }
        // Frozen exemption, fixed by identity at write time rather than
        // by position: the newest user message that carries photos and
        // the newest tool batch keep every image until a newer photo
        // message or tool batch replaces them. A later text-only user
        // message or final assistant answer does not end the exemption,
        // so nothing already sent flips out of the prefix between turns.
        // Exempt images also do not consume the older-image quota.
        val exemptUser = history.indexOfLast {
            it.role == Role.USER && (it.imageData.isNotEmpty() || it.images.isNotEmpty())
        }
        val latestBatch = history.indexOfLast { it.role == Role.ASSISTANT && it.toolCalls.isNotEmpty() }
        val freshToolIds = history.getOrNull(latestBatch)
            ?.toolCalls.orEmpty().mapTo(hashSetOf()) { it.id }
        fun isExempt(index: Int): Boolean {
            if (imagePressure.evictExemptImages) return false
            val m = history[index]
            return index == exemptUser || (m.role == Role.TOOL && m.toolCallId in freshToolIds)
        }

        // Tool truncation, high/low water over stale excess chars. The
        // newest batch and the most recent results are never stale.
        val toolIndices = history.indices.filter { history[it].role == Role.TOOL }
        val recentIndices = toolIndices.takeLast(recentFull.coerceAtLeast(0)).toSet()
        // Results from the current turn (after the latest user message)
        // are never stale: the model is still acting on them, and
        // shrinking them rewrites the warm prefix for output it may
        // need verbatim. Older results become eligible only on a
        // compaction fold or past the hard ceiling. Steering messages
        // are user-role too, so the fold-only guard below covers them.
        // tool_search results carry loaded schemas the model calls
        // from, so they are never truncated either.
        val lastUser = history.indexOfLast { it.role == Role.USER }
        val staleIndices = toolIndices.filter {
            it !in recentIndices && !isExempt(it) &&
                (lastUser < 0 || it < lastUser) &&
                history[it].toolName != com.androidharness.app.tools.ToolSearchTool.NAME
        }
        val staleExcess = staleIndices.sumOf { staleExcessChars(history[it], maxChars) }
        val presentExcess = staleIndices.sumOf { presentExcessChars(history[it], maxChars) }
        val highWater = staleHighWaterChars(contextTokens)
        // Maximum cache tradeoff: stale-output hygiene never
        // rewrites a warm turn boundary below the hard ceiling.
        // The batch runs on the folded tail after compaction, where
        // the prefix is already cold, or past the hard ceiling,
        // where context or request size is the binding limit.
        //
        // The warm gate and quota count present excess only, never
        // the marker excess of results already truncated. Marker
        // excess is cumulative-ever removed chars: once it passed
        // the hard ceiling on its own, the gate stayed open forever
        // and every quantized span crossing truncated the next
        // aging results at the recent-window edge, rewriting a
        // sent TOOL message near the tail every few rounds (device:
        // history change at msg[223](TOOL), count 238->241, 6,546
        // uncached) although the excess actually occupying context
        // was far below the ceiling. This is the same present-only
        // rule the image pool below already follows for stamped
        // refs. On a fold the prefix is cold by design, so the
        // marker-inclusive quota stays: it shrinks the retained
        // tail hardest exactly when rewriting is free, and replay
        // keys then freeze that boundary for warm passes.
        val foldBatch = imagePressure.policyEvictionAllowed
        val removal = when {
            foldBatch ->
                batchRemoval(staleExcess, highWater, staleLowWaterChars(contextTokens))
            presentExcess <= highWater * STALE_HARD_WATER_MULTIPLE -> 0L
            else ->
                batchRemoval(presentExcess, highWater, staleLowWaterChars(contextTokens))
        }
        val truncatedIndices = HashSet<Int>()
        if (removal > 0) {
            var removed = 0L
            for (index in staleIndices) {
                if (removed >= removal) break
                // Warm quota is present chars, so already-truncated
                // results neither consume it nor enter the set.
                val excess = if (foldBatch) staleExcessChars(history[index], maxChars)
                    else presentExcessChars(history[index], maxChars)
                if (excess <= 0L) continue
                truncatedIndices += index
                removed += excess
            }
        }

        // Older-image pool: present bytes can evict; already-stamped
        // refs are identity to preserve, not present pressure. The
        // old math counted stamped images toward every cap, so after
        // one batch to 38 of Meta's 50 cap, each new screenshot made
        // the total 52 and slid the boundary by one oldest image,
        // rewriting early history every round. Trigger math below
        // uses present images only, and distribution starts from the
        // exact stamped set instead of a stamped count floor.
        data class Pool(
            val index: Int,
            val presentCount: Int,
            val presentChars: Long,
            val stamped: Int,
        )
        val pool = history.indices.mapNotNull { index ->
            if (isExempt(index)) return@mapNotNull null
            val m = history[index]
            // Stamps are only believable while the stamped bytes are
            // actually missing; a rehydrated copy carries full data and
            // its stamps are stale.
            val missing = (m.images.size - m.imageData.size).coerceAtLeast(0)
            val stampedRefs = m.images.take(missing).filter { it.evictedBase64Chars != null }
            if (m.imageData.isEmpty() && stampedRefs.isEmpty()) null else Pool(
                index = index,
                presentCount = m.imageData.size,
                presentChars = m.imageData.sumOf { it.base64.length.toLong() },
                stamped = stampedRefs.size,
            )
        }
        val olderPresentCount = pool.sumOf { it.presentCount }
        val olderPresentChars = pool.sumOf { it.presentChars }
        // Exempt images ride in the same request, so provider caps
        // count them; only the older pool can evict.
        val exemptCount = history.indices.filter { isExempt(it) }
            .sumOf { history[it].imageData.size }
        val exemptChars = history.indices.filter { isExempt(it) }
            .sumOf { history[it].imageData.sumOf { d -> d.base64.length.toLong() } }
        val totalPresentCount = olderPresentCount + exemptCount
        val totalPresentChars = olderPresentChars + exemptChars
        fun evictForByteCap(cap: Long): Int {
            if (cap == Long.MAX_VALUE || totalPresentChars <= cap) return 0
            // Low watermark: half the cap. A forced batch already
            // rebills the suffix, so three quarters still evicted
            // every turn or two in screenshot bursts. Half keeps the
            // newest images and makes the next forced batch rare.
            val target = cap / 2
            var removedChars = 0L
            var count = 0
            outer@ for (entry in pool) {
                val m = history[entry.index]
                for (data in m.imageData) {
                    if (totalPresentChars - removedChars <= target) break@outer
                    removedChars += data.base64.length.toLong()
                    count++
                }
            }
            return count
        }
        data class Candidate(
            val trigger: String,
            val evictions: Int,
            val capValue: Long,
            val forced: Boolean,
            val priority: Int,
        )
        val candidates = mutableListOf<Candidate>()
        if (maxImages != Int.MAX_VALUE) {
            val evictions = (olderPresentCount - maxImages).coerceAtLeast(0)
            if (evictions > 0) candidates += Candidate(
                "budget", evictions, maxImages.toLong(), true, 3)
        }
        if (totalPresentCount > imagePressure.hardMaxImages) {
            val target = (imagePressure.hardMaxImages / 2).coerceAtLeast(1)
            candidates += Candidate(
                "count",
                (totalPresentCount - target).coerceAtLeast(0),
                imagePressure.hardMaxImages.toLong(), true, 0)
        }
        evictForByteCap(imagePressure.hardMaxImageChars).takeIf { it > 0 }?.let {
            candidates += Candidate(
                "bytes", it, imagePressure.hardMaxImageChars, true, 1)
        }
        if (imagePressure.relieveImages > 0) {
            // Context relief is forced, so use the same low watermark
            // when a provider count cap is known: one prefix break
            // should not be followed by another next turn.
            val lowWatermarkEvictions =
                if (imagePressure.hardMaxImages == Int.MAX_VALUE) 0
                else (totalPresentCount -
                    (imagePressure.hardMaxImages / 2).coerceAtLeast(1))
                    .coerceAtLeast(0)
            candidates += Candidate(
                "relief",
                maxOf(imagePressure.relieveImages, lowWatermarkEvictions),
                imagePressure.relieveImages.toLong(), true, 2)
        }
        val policyCaps = listOf(
            "policy" to imagePressure.policyMaxImageChars,
            "heap" to imagePressure.heapMaxImageChars,
            "soft" to imagePressure.softMaxImageChars,
        ).filter { (_, cap) -> cap != Long.MAX_VALUE && totalPresentChars > cap }
        val policyAllowed = imagePressure.policyEvictionAllowed &&
            !deferImageEviction && !imagePressure.restartReplay
        val deferredTriggers = if (policyAllowed) emptyList()
            else policyCaps.map { it.first }
        if (policyAllowed) {
            policyCaps.forEachIndexed { index, (trigger, cap) ->
                evictForByteCap(cap).takeIf { it > 0 }?.let {
                    candidates += Candidate(trigger, it, cap, false, 4 + index)
                }
            }
        }
        val chosen = candidates
            .filter { it.evictions > 0 }
            .sortedWith(compareByDescending<Candidate> { it.evictions }
                .thenBy { it.priority })
            .firstOrNull()
        var additionalEvictions = (chosen?.evictions ?: 0)
            .coerceAtMost(olderPresentCount)

        // Preserve each already-stamped image exactly, then distribute
        // only additional evictions oldest first across present data.
        // A count floor could swap eviction onto an earlier image that
        // just left exemption and resurrect a later stamped image.
        val evictByIndex = HashMap<Int, Int>()
        for (entry in pool) {
            if (entry.stamped > 0) evictByIndex[entry.index] = entry.stamped
        }
        var toEvict = additionalEvictions
        for (entry in pool) {
            if (toEvict <= 0) break
            val here = minOf(entry.presentCount, toEvict)
            if (here > 0) {
                evictByIndex[entry.index] = (evictByIndex[entry.index] ?: 0) + here
            }
            toEvict -= here
        }
        val poolByIndex = pool.associateBy { it.index }
        var remainingAdditional = additionalEvictions
        var additionalBoundary: Int? = null
        var additionalEvictedChars = 0L
        for (entry in pool) {
            if (remainingAdditional <= 0) break
            val here = minOf(entry.presentCount, remainingAdditional)
            if (here > 0) {
                if (additionalBoundary == null) additionalBoundary = entry.index
                additionalEvictedChars += history[entry.index].imageData
                    .take(here).sumOf { it.base64.length.toLong() }
            }
            remainingAdditional -= here
        }
        val evictionReport = ImageEvictionReport(
            trigger = when {
                additionalEvictions > 0 -> chosen?.trigger
                replayedEvictions > 0 -> "replay"
                else -> null
            },
            capValue = chosen?.capValue ?: 0L,
            presentCountBefore = totalPresentCount + replayedEvictions,
            presentCountAfter = totalPresentCount - additionalEvictions,
            presentCharsBefore = totalPresentChars + replayedChars,
            presentCharsAfter = totalPresentChars - additionalEvictedChars,
            evictedCount = additionalEvictions + replayedEvictions,
            boundaryIndex = additionalBoundary ?: replayBoundary,
            deferredTriggers = deferredTriggers,
            forced = chosen?.forced ?: false,
            compactionFoldAvailable = imagePressure.compactionFoldAvailable,
        )

        val withEvictedImages = history.indices.map { index ->
            val m = history[index]
            if (isExempt(index)) {
                if (m.imageData.isEmpty() && m.images.isEmpty()) m
                else imageContextState(clearStamps(m), m.imageData, "not_in_current_context", "")
            } else {
                val entry = poolByIndex[index]
                if (entry == null) {
                    // No image bytes in this request. Saved metadata is
                    // listed separately and is not visual evidence.
                    imageContextState(m, emptyList(), "attachment_unavailable", "No image bytes are included in this request. Saved metadata is listed separately and is not visual evidence.")
                } else {
                    val evictHere = evictByIndex[index] ?: 0
                    val keepData = (entry.presentCount - (evictHere - entry.stamped))
                        .coerceIn(0, m.imageData.size)
                    val keptSlice = m.imageData.takeLast(keepData)
                    val stamped = stampEvicted(m, entry.stamped, evictHere)
                    val note = when {
                        evictHere == 0 -> ""
                        keepData > 0 -> "Some attachments are omitted from this request under image pressure. Saved image files were not deleted; request the image_id again if needed."
                        else -> "This older attachment is omitted from the current request only. Its saved image file was not deleted; request image_id again before making visual claims."
                    }
                    imageContextState(stamped, keptSlice, "not_in_current_context", note)
                }
            }
        }

        val result = withEvictedImages.mapIndexed { i, m ->
            // Already-shrunk bytes are sent history: truncating them
            // again rewrites the prefix and breaks marker-based
            // replay identity, on a fold as much as warm.
            if (i !in truncatedIndices || m.text.length <= maxChars ||
                hasOwnTruncationMarker(m)) m
            else m.copy(text = truncate(m.text, maxChars, m.toolCallId))
        }
        return result to evictionReport
    }

    private fun evictionKeyBase(ref: com.androidharness.app.core.ImageRef): String =
        (ref.imageId ?: "") + "\u0000" + ref.name

    /**
     * Hashed identity of one image occurrence in stable history, for
     * persisting the eviction boundary beside the hash-only prefix
     * snapshot. Occurrence disambiguates the same image attached
     * twice; appends never renumber earlier occurrences. Hash only:
     * image names and ids never persist in the snapshot store.
     */
    internal fun evictionKey(
        ref: com.androidharness.app.core.ImageRef,
        occurrence: Int,
    ): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest((evictionKeyBase(ref) + "\u0000" + occurrence)
                .toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /** Keys of every stamped (evicted) ref in [messages], in stable order. */
    internal fun evictedImageKeys(messages: List<ChatMessage>): Set<String> {
        val occurrences = HashMap<String, Int>()
        val keys = LinkedHashSet<String>()
        for (message in messages) {
            if (message.ephemeral) continue
            for (ref in message.images) {
                val base = evictionKeyBase(ref)
                val occurrence = occurrences.getOrDefault(base, 0)
                occurrences[base] = occurrence + 1
                if (ref.evictedBase64Chars != null) keys += evictionKey(ref, occurrence)
            }
        }
        return keys
    }

    private fun truncationKeyBase(message: ChatMessage): String =
        (message.toolCallId ?: "") + "\u0000" + (message.toolName ?: "")

    /**
     * Hashed identity of one tool-result occurrence at one original
     * length, for persisting the truncation boundary beside the
     * hash-only prefix snapshot. The original length is part of the
     * key so a restored answer version or edited history carrying a
     * different result under a recycled call id never replays onto
     * bytes that were not truncated. Hash only: call ids and tool
     * names never persist in the snapshot store.
     */
    internal fun truncationKey(
        message: ChatMessage,
        occurrence: Int,
        originalChars: Int,
    ): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest((truncationKeyBase(message) + "\u0000" + occurrence +
                "\u0000" + originalChars).toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /**
     * Occurrence-free identity of one truncated tool result: hash of
     * the call identity, original length, and the exact truncated
     * bytes sent. The DB reload recomputes the same truncated bytes
     * deterministically from the full text, so replay matches even
     * when compaction slicing renumbered occurrences. A different
     * result under a recycled call id produces different truncated
     * bytes and never matches. Hash only, like [truncationKey].
     */
    internal fun truncationContentKey(
        message: ChatMessage,
        truncatedText: String,
        originalChars: Int,
    ): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest((truncationKeyBase(message) + "\u0000content\u0000" +
                originalChars + "\u0000" + truncatedText)
                .toByteArray(Charsets.UTF_8))
        return "c" + digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /**
     * Keys of every tool result in [messages] already carrying this
     * object's truncation marker, in stable order. The marker names
     * the removed char count, so the original length (removed plus
     * the cap the batch truncated to) is recoverable from the sent
     * bytes alone and matches the DB reload's full length.
     */
    internal fun truncatedToolKeys(messages: List<ChatMessage>): Set<String> {
        val occurrences = HashMap<String, Int>()
        val keys = LinkedHashSet<String>()
        for (message in messages) {
            if (message.ephemeral || message.role != Role.TOOL) continue
            val base = truncationKeyBase(message)
            val occurrence = occurrences.getOrDefault(base, 0)
            occurrences[base] = occurrence + 1
            if (message.text.length > STALE_TOOL_CHARS) continue
            val marker = TRUNCATED_MARKER.find(message.text) ?: continue
            val callId = message.toolCallId
            if (callId != null &&
                !message.text.contains(
                    "tool_call_id=${kotlinx.serialization.json.JsonPrimitive(callId)}")) continue
            val removed = marker.groupValues[1].toIntOrNull() ?: continue
            keys += truncationKey(message, occurrence, removed + STALE_TOOL_CHARS)
            keys += truncationContentKey(
                message, message.text, removed + STALE_TOOL_CHARS)
        }
        return keys
    }

    /**
     * Drop eviction stamps once the bytes are present again. Stamps
     * on refs whose bytes are still missing survive: an exempt
     * message can carry a replayed eviction (the rejection path
     * evicts exempt batches), and clearing its stamp would drop
     * the key from the next snapshot, resurrecting the image on
     * the following turn and rewriting the suffix.
     */
    private fun clearStamps(message: ChatMessage): ChatMessage {
        if (message.images.none { it.evictedBase64Chars != null }) return message
        val missing = (message.images.size - message.imageData.size)
            .coerceAtLeast(0)
        return message.copy(images = message.images.mapIndexed { index, ref ->
            if (ref.evictedBase64Chars == null || index < missing) ref
            else ref.copy(evictedBase64Chars = null)
        })
    }

    /**
     * Stamp the first [evictHere] refs of [message] with the base64
     * length each eviction removed. Refs before [alreadyStamped] keep
     * their stamp; the rest map onto the still-present image data in
     * order. Refs beyond the eviction are cleared, since their bytes
     * are being kept.
     */
    private fun stampEvicted(message: ChatMessage, alreadyStamped: Int, evictHere: Int): ChatMessage {
        if (message.images.isEmpty()) return message
        val images = message.images.mapIndexed { refIndex, ref ->
            when {
                refIndex < alreadyStamped && refIndex < evictHere -> ref
                refIndex < evictHere -> {
                    val dataIndex = refIndex - alreadyStamped
                    val length = message.imageData.getOrNull(dataIndex)?.base64?.length
                    if (length == null) ref.copy(evictedBase64Chars = null)
                    else ref.copy(evictedBase64Chars = length)
                }
                else -> if (ref.evictedBase64Chars == null) ref else ref.copy(evictedBase64Chars = null)
            }
        }
        return if (images == message.images) message else message.copy(images = images)
    }

    /**
     * Strips all base64 image data from messages while inserting a text notice
     * so text-only models understand an image was previously present without
     * receiving unsupported binary payloads.
     */
    fun stripImages(
        messages: List<ChatMessage>,
        note: String = "[Attached image omitted: active model does not support image input. Call view_image_ocr to read its text.]",
        /** Text read from an image on the device, sent in its place when there is some. */
        textFor: (com.androidharness.app.core.ImageRef) -> String? = { null },
    ): List<ChatMessage> = messages.map { m ->
        if (m.imageData.isEmpty()) {
            m
        } else {
            val names = m.images.joinToString(", ") { it.name }.ifEmpty { "image" }
            val read = m.images.mapNotNull { ref -> textFor(ref)?.let { ref to it } }
            val placeholder = if (read.isEmpty()) "$note ($names)" else read.joinToString("\n\n") { (ref, text) ->
                com.androidharness.app.data.ImageText.block(ref.caption ?: ref.name, text)
            }
            val newText = if (m.text.isNotBlank()) "${m.text}\n\n$placeholder" else placeholder
            imageContextState(m, emptyList(), "images_disabled", note).let { stripped ->
                if (stripped.text == m.text) stripped.copy(text = newText) else stripped
            }
        }
    }

    /** Keep model-facing status honest when context pruning removes an actual attachment. */
    private fun imageContextState(message: ChatMessage, kept: List<com.androidharness.app.core.ImageData>, error: String, note: String): ChatMessage {
        return com.androidharness.app.tools.ImageInspectionDelivery.update(message, kept, error, note)
    }

    fun summaryMessage(summary: String): ChatMessage = ChatMessage(
        role = Role.SYSTEM,
        text = "${AgentEngine.COMPACTION_PREFIX}\n\n$summary",
    )

    /**
     * Marker prefix of the user-visible compaction notice line; the summary
     * itself stays hidden, this tells the user the transcript was folded.
     */
    const val COMPACTION_NOTICE_PREFIX = "[Context compacted:"

    fun compactionNotice(): ChatMessage = ChatMessage(
        role = Role.SYSTEM,
        text = "$COMPACTION_NOTICE_PREFIX earlier messages were summarized; full history is still available]",
    )

    fun isCompactionNotice(text: String): Boolean = text.startsWith(COMPACTION_NOTICE_PREFIX)

    /**
     * Two folds in one turn persist two notices back to back. The second
     * line tells the user nothing the first did not, so the transcript
     * renders one. Notices separated by real messages both render.
     */
    fun isDuplicateCompactionNotice(previousText: String?, text: String): Boolean =
        isCompactionNotice(text) && previousText != null && isCompactionNotice(previousText)

    /**
     * Model-facing slice: last compaction summary plus everything after it,
     * with stale tool dumps truncated. The UI still sees the full transcript.
     *
     * [contextTokens] is the active model's context window and scales the
     * stale thresholds exactly as in [shrinkToolResults]; the legacy
     * fixed thresholds apply only when it is 0 (unknown window), so a
     * caller that knows the window must pass it or a large-window chat
     * batches truncation far more often than the scaled policy intends.
     * Policy hygiene is fold-only below the hard ceilings, so this
     * slice cannot rewrite a warm prefix on a schedule. Callers pass
     * policyEvictionAllowed only for a folded tail after compaction.
     */
    fun forModel(
        history: List<ChatMessage>,
        contextTokens: Int = 0,
        deferImageEviction: Boolean = false,
        deferToolTruncation: Boolean = false,
        imagePressure: ImagePressure = ImagePressure.NONE,
        replayTruncatedKeys: Set<String> = emptySet(),
        replayEvictedKeys: Set<String> = emptySet(),
    ): List<ChatMessage> {
        val lastSummary = history.indexOfLast {
            it.role == Role.SYSTEM && it.text.startsWith(AgentEngine.COMPACTION_PREFIX)
        }
        val sliced = if (lastSummary >= 0) history.subList(lastSummary, history.size) else history
        return shrinkToolResults(
            sliced,
            deferImageEviction = deferImageEviction,
            contextTokens = contextTokens,
            deferToolTruncation = deferToolTruncation,
            imagePressure = imagePressure,
            replayTruncatedKeys = replayTruncatedKeys,
            replayEvictedKeys = replayEvictedKeys,
        ).map(Steering::forModel)
    }

    private fun truncate(text: String, maxChars: Int, toolCallId: String?): String {
        val recovery = toolCallId?.let { " Use read_tool_output with tool_call_id=${kotlinx.serialization.json.JsonPrimitive(it)} and offset/limit to retrieve omitted text." }.orEmpty()
        val marker = "\n[truncated ${text.length - maxChars} chars of tool output.$recovery]\n"
        val keep = ((maxChars - marker.length) / 2).coerceAtLeast(64)
        // Code-point-safe cuts: replay recomputes these bytes from
        // the DB full text and hashes them for the content key, so
        // a lone surrogate at either cut would make the sent bytes
        // serialize differently per wire and never match cleanly.
        // Pre-fix sent bytes still replay via the occurrence key,
        // whose original-length input is unchanged.
        val headEnd = com.androidharness.app.core.ToolOutputText.safeHeadEnd(text, keep)
        val tailStart = com.androidharness.app.core.ToolOutputText
            .safeTailStart(text, text.length - keep)
        return text.substring(0, headEnd) + marker + text.substring(tailStart)
    }
}

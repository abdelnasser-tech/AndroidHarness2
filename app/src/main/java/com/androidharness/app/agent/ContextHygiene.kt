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
     * Maximum number of recent images to keep in model context across the
     * older conversation. The newest user photo message and the newest
     * tool batch are additionally retained in full, see the frozen
     * exemption note in [shrinkToolResults].
     */
    const val MAX_CONTEXT_IMAGES = 2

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
     * Tradeoff: up to the high water mark of stale excess stays in
     * context, bounded so context cannot grow without limit, and
     * compaction still bounds the total.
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
     * Mid-turn hard ceiling as a multiple of the high water mark.
     * Below it a deferred (mid-turn) pass never truncates: the batch
     * waits for the turn boundary or compaction instead of rewriting
     * the prefix the current turn is actively reusing. Past it the
     * quantized batch still runs so one very long turn stays bounded.
     */
    const val STALE_HARD_WATER_MULTIPLE = 3L

    /**
     * Older images evict in whole batches of this many beyond the quota.
     * Raised from 4, then 8, then 16: eviction rewrites the prefix from the
     * evicted image on (device evidence: one mid-turn batch dropped
     * cached tokens from 233,716 to 116,980), while a kept image mostly
     * re-bills at the cached rate, and the byte high water mark below
     * bounds the total either way.
     */
    const val IMAGE_STEP = 32

    /** Older-image base64 chars: evict in one batch past this, down toward the low mark. */
    const val IMAGE_HIGH_WATER_CHARS = 4_000_000L
    const val IMAGE_LOW_WATER_CHARS = 2_000_000L

    /**
     * Context-scaled older-image byte marks, mirroring the stale-tool
     * scaling. A kept image re-bills mostly at the cached rate (about
     * 1-2k image tokens), while one eviction batch rewrites history
     * from the evicted image on and re-bills the whole suffix behind
     * it uncached: on device each mid-turn batch cost 55-65k cached
     * tokens, more than keeping a whole step of images for dozens of
     * rounds. So on a 1M-token window the high mark is 8M base64
     * chars (roughly 20-40 screenshots) with a 4M-char batch span,
     * floored at the legacy pair for small or unknown windows and
     * capped so heap and context stay bounded on huge windows.
     * Compaction normally folds a screenshot-heavy chat before the
     * batch is due, and hygiene then runs on the folded tail.
     */
    fun imageHighWaterChars(contextTokens: Int): Long =
        if (contextTokens <= 0) IMAGE_HIGH_WATER_CHARS
        else (contextTokens.toLong() * 8).coerceIn(IMAGE_HIGH_WATER_CHARS, 16_000_000L)

    fun imageLowWaterChars(contextTokens: Int): Long =
        imageHighWaterChars(contextTokens) / 2

    /**
     * Mid-turn deferral ceiling, four times the scaled high mark
     * (32M base64 chars at 1M context, about 32MB of Latin-1 string
     * heap under the large heap). Eviction inside a turn rewrites
     * early history and busts the warm prefix the turn is actively
     * reusing, and screenshot batches entering the older pool every
     * few rounds crossed the old fixed 8M ceiling repeatedly, so a
     * deferred pass now evicts only past this ceiling or four full
     * count steps beyond quota; the normal batch runs at the next
     * turn boundary or on the folded tail after compaction.
     */
    fun imageHardWaterChars(contextTokens: Int): Long =
        imageHighWaterChars(contextTokens) * 4

    /** Legacy fixed ceiling, now the unknown-window hard mark. */
    const val IMAGE_HARD_WATER_CHARS = 16_000_000L

    /** Legacy name for the older-image byte cap, now the high water mark. */
    const val MAX_OLDER_IMAGE_CHARS = IMAGE_HIGH_WATER_CHARS

    private val TRUNCATED_MARKER = Regex("""\[truncated (\d+) chars of tool output\.""")

    /**
     * Excess chars a stale tool result contributes, recovered from the
     * truncation marker when the working copy was already shrunk, so the
     * boundary math sees the same total as a DB reload of the full text.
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
        maxImages: Int = MAX_CONTEXT_IMAGES,
        /**
         * True for rounds after the first in a turn: image eviction is
         * deferred to the turn boundary unless the hard ceiling is
         * passed, so a batch never rewrites early history mid-turn.
         * An explicit zero budget still evicts immediately.
         */
        deferImageEviction: Boolean = false,
        /** Model context window in tokens, 0 when unknown. Scales stale thresholds. */
        contextTokens: Int = 0,
        /**
         * True for rounds after the first in a turn: stale truncation
         * is deferred to the turn boundary or compaction unless the
         * hard ceiling is passed, mirroring image eviction.
         */
        deferToolTruncation: Boolean = false,
    ): List<ChatMessage> {
        // Working bytes must equal DB bytes: a tool result longer than
        // the storage cap is clamped in the DB, so clamp it here too,
        // before its first send, instead of letting the reload differ
        // from what the model already saw. Idempotent on DB text.
        val history = rawHistory.map { message ->
            if (message.role != Role.TOOL) message
            else message.copy(text = com.androidharness.app.data.clampForStorage(message.text))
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
            val m = history[index]
            return index == exemptUser || (m.role == Role.TOOL && m.toolCallId in freshToolIds)
        }

        // Tool truncation, high/low water over stale excess chars. The
        // newest batch and the most recent results are never stale.
        val toolIndices = history.indices.filter { history[it].role == Role.TOOL }
        val recentIndices = toolIndices.takeLast(recentFull.coerceAtLeast(0)).toSet()
        // Results from the current turn (after the latest user message)
        // are never stale: the model is still acting on them, and
        // shrinking them mid-turn rewrites the warm prefix for output
        // it may need verbatim. They become eligible next turn, when
        // the batch can run once at the boundary. Steering messages
        // are user-role too, so the mid-turn deferral below is the
        // guard there. tool_search results carry loaded schemas the
        // model calls from, so they are never truncated either.
        val lastUser = history.indexOfLast { it.role == Role.USER }
        val staleIndices = toolIndices.filter {
            it !in recentIndices && !isExempt(it) &&
                (lastUser < 0 || it < lastUser) &&
                history[it].toolName != com.androidharness.app.tools.ToolSearchTool.NAME
        }
        val staleExcess = staleIndices.sumOf { staleExcessChars(history[it], maxChars) }
        val highWater = staleHighWaterChars(contextTokens)
        val removal = if (deferToolTruncation &&
            staleExcess <= highWater * STALE_HARD_WATER_MULTIPLE) 0L
            else batchRemoval(staleExcess, highWater, staleLowWaterChars(contextTokens))
        val truncatedIndices = HashSet<Int>()
        if (removal > 0) {
            var removed = 0L
            for (index in staleIndices) {
                if (removed >= removal) break
                truncatedIndices += index
                removed += staleExcessChars(history[index], maxChars)
            }
        }

        // Older-image pool: every non-exempt image, including ones an
        // earlier batch already evicted from the working copy. Their
        // ref stamps carry the evicted base64 lengths, so pool count
        // and chars match a DB reload where the bytes resolve again.
        data class Pool(val index: Int, val count: Int, val chars: Long, val stamped: Int)
        val pool = history.indices.mapNotNull { index ->
            if (isExempt(index)) return@mapNotNull null
            val m = history[index]
            // Stamps are only believable while the stamped bytes are
            // actually missing; a rehydrated copy carries full data and
            // its stamps are stale.
            val missing = (m.images.size - m.imageData.size).coerceAtLeast(0)
            val stampedRefs = m.images.take(missing).filter { it.evictedBase64Chars != null }
            val count = m.imageData.size + stampedRefs.size
            if (count == 0) null else Pool(
                index = index,
                count = count,
                chars = m.imageData.sumOf { it.base64.length.toLong() } +
                    stampedRefs.sumOf { (it.evictedBase64Chars ?: 0).toLong() },
                stamped = stampedRefs.size,
            )
        }
        val olderCount = pool.sumOf { it.count }
        val olderChars = pool.sumOf { it.chars }
        val countExcess = (olderCount - maxImages).coerceAtLeast(0)
        // An explicit zero budget (images off) evicts the older pool
        // immediately, no stepping. The frozen exemption still holds:
        // the newest batch and photo message are never shrunk here.
        var evictImages = if (maxImages == 0) countExcess
            else (countExcess / IMAGE_STEP) * IMAGE_STEP
        val byteRemoval = batchRemoval(olderChars, imageHighWaterChars(contextTokens), imageLowWaterChars(contextTokens))
        if (byteRemoval > 0 && maxImages > 0) {
            // One batch down toward the low water mark, oldest first,
            // but never below the quota: bytes alone do not evict the
            // images the quota promises to keep.
            var removedChars = 0L
            var byteEvict = 0
            outer@ for (entry in pool) {
                val m = history[entry.index]
                val lengths = m.images.take(entry.stamped).map { (it.evictedBase64Chars ?: 0).toLong() } +
                    m.imageData.map { it.base64.length.toLong() }
                for (length in lengths) {
                    if (removedChars >= byteRemoval) break@outer
                    removedChars += length
                    byteEvict++
                }
            }
            evictImages = maxOf(evictImages, minOf(byteEvict, countExcess))
        }
        if (deferImageEviction && maxImages > 0 &&
            olderChars <= imageHardWaterChars(contextTokens) && countExcess < 4 * IMAGE_STEP) {
            // Mid-turn: keep every older image this round. The batch
            // runs at the next turn boundary instead of rewriting the
            // prefix the current turn is reusing. Past the hard
            // ceiling the quantized batch above still runs, so context
            // stays bounded even in a very long turn.
            evictImages = 0
        }

        // Distribute the eviction oldest first, stamping each evicted
        // ref with its base64 length for the next working-copy pass.
        val evictByIndex = HashMap<Int, Int>()
        var toEvict = evictImages
        for (entry in pool) {
            if (toEvict <= 0) break
            val here = minOf(entry.count, toEvict)
            evictByIndex[entry.index] = here
            toEvict -= here
        }
        val poolByIndex = pool.associateBy { it.index }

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
                    val keepTotal = entry.count - evictHere
                    val keepData = minOf(m.imageData.size, keepTotal)
                    val keptSlice = m.imageData.takeLast(keepData)
                    val stamped = stampEvicted(m, entry.stamped, evictHere)
                    val note = when {
                        evictHere == 0 -> ""
                        keepTotal > 0 -> "Some attachments are omitted from this request's older-image budget. Saved image files were not deleted; request the image_id again if needed."
                        else -> "This older attachment is omitted from the current request only. Its saved image file was not deleted; request image_id again before making visual claims."
                    }
                    imageContextState(stamped, keptSlice, "not_in_current_context", note)
                }
            }
        }

        return withEvictedImages.mapIndexed { i, m ->
            if (i !in truncatedIndices || m.text.length <= maxChars) m
            else m.copy(text = truncate(m.text, maxChars, m.toolCallId))
        }
    }

    /** Drop eviction stamps once the bytes are present again. */
    private fun clearStamps(message: ChatMessage): ChatMessage =
        if (message.images.none { it.evictedBase64Chars != null }) message
        else message.copy(images = message.images.map {
            if (it.evictedBase64Chars == null) it else it.copy(evictedBase64Chars = null)
        })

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
     * [deferImageEviction] and [deferToolTruncation] thread the mid-turn
     * deferral through unchanged: a mid-turn caller passes true so this
     * slice cannot rewrite the prefix the current turn is reusing below
     * the hard ceilings.
     */
    fun forModel(
        history: List<ChatMessage>,
        contextTokens: Int = 0,
        deferImageEviction: Boolean = false,
        deferToolTruncation: Boolean = false,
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
        ).map(Steering::forModel)
    }

    private fun truncate(text: String, maxChars: Int, toolCallId: String?): String {
        val recovery = toolCallId?.let { " Use read_tool_output with tool_call_id=${kotlinx.serialization.json.JsonPrimitive(it)} and offset/limit to retrieve omitted text." }.orEmpty()
        val marker = "\n[truncated ${text.length - maxChars} chars of tool output.$recovery]\n"
        val keep = ((maxChars - marker.length) / 2).coerceAtLeast(64)
        return text.take(keep) + marker + text.takeLast(keep)
    }
}

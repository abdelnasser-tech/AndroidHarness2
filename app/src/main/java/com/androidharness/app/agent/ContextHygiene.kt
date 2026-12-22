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
     * not provider limits, so they defer to a turn boundary or the
     * folded tail after compaction instead of rewriting early history
     * and re-billing the suffix during a screenshot-heavy turn. No
     * pressure, no eviction: count, bytes, and age alone never
     * schedule a batch below the provider count cap.
     */
    data class ImagePressure(
        /** Provider image-count ceiling for the whole request, exempt images included. */
        val hardMaxImages: Int = Int.MAX_VALUE,
        /** AH2 policy ceiling on total image base64 chars; boundary only. */
        val hardMaxImageChars: Long = Long.MAX_VALUE,
        /** Heap-retention ceiling applied at boundaries only. */
        val softMaxImageChars: Long = Long.MAX_VALUE,
        /** Older images to drop for context relief when compaction cannot fold. */
        val relieveImages: Int = 0,
        /**
         * Live heap-signal ceiling, boundary only. Separate from the
         * provider count cap so a restart replay can skip it: reopening a long chat
         * resolves every image into the heap and trips trim callbacks
         * on cold start, and letting that signal batch-evict on the
         * first request rewrites history the provider may still hold
         * cached. The signal still applies from the next request on.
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
    ) {
        companion object { val NONE = ImagePressure() }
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
         * is re-derived from whatever caps happen to apply on cold
         * start: a heap signal evicts deeper, no signal resurrects
         * evicted images, and either rewrites early history on the
         * restart request. Replay re-stamps exactly that set first;
         * hard caps may still batch further, oldest first.
         */
        replayEvictedKeys: Set<String> = emptySet(),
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
        val clamped = rawHistory.map { message ->
            if (message.role != Role.TOOL) message
            else message.copy(text = com.androidharness.app.data.clampForStorage(message.text))
        }
        // Replay the persisted eviction boundary before any cap math:
        // drop the resolved bytes of exactly the refs the last sent
        // request had evicted and stamp them with their lengths, so
        // the pool totals below match the working copy that sent it.
        // Only aligned messages replay (every ref resolved, data in
        // ref order); a message with unresolved refs falls back to
        // cap re-derivation rather than guessing the alignment.
        val history = if (replayEvictedKeys.isEmpty()) clamped else {
            val occurrences = HashMap<String, Int>()
            clamped.map { message ->
                if (message.ephemeral || message.images.isEmpty()) return@map message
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
                else message.copy(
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
            if (totalPresentChars <= cap) return 0
            // Batch headroom: evict present images down to about
            // three quarters of the cap. Appends then stay free until
            // present chars cross the cap again.
            val target = cap / 4 * 3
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
        var additionalEvictions = (olderPresentCount - maxImages).coerceAtLeast(0)
        // Same headroom on the count cap: down to about three
        // quarters (a 50 cap batches present images to 38).
        val countTarget = imagePressure.hardMaxImages -
            (imagePressure.hardMaxImages / 4).coerceAtLeast(1)
        additionalEvictions = maxOf(additionalEvictions,
            if (totalPresentCount > imagePressure.hardMaxImages) {
                (totalPresentCount - countTarget).coerceAtLeast(0)
            } else 0,
            imagePressure.relieveImages.coerceAtLeast(0))
        if (!deferImageEviction) {
            // Char caps are policy, not provider rejection limits.
            // Mid-turn they used to batch at msg[103] in a screenshot
            // turn and re-bill the whole suffix, even with the image
            // count under Meta's 50 cap. Defer them to the turn
            // boundary or folded tail, where one batch to three
            // quarters still bounds heap and payload.
            additionalEvictions = maxOf(additionalEvictions,
                evictForByteCap(imagePressure.hardMaxImageChars))
            if (!imagePressure.restartReplay) {
                // Heap and soft caps also stay off the restart replay
                // request, where cold-start trim callbacks from
                // resolving history would otherwise batch-evict
                // against a possibly warm provider prefix.
                additionalEvictions = maxOf(additionalEvictions,
                    evictForByteCap(imagePressure.heapMaxImageChars),
                    evictForByteCap(imagePressure.softMaxImageChars))
            }
        }
        additionalEvictions = additionalEvictions.coerceAtMost(olderPresentCount)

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

        return withEvictedImages.mapIndexed { i, m ->
            if (i !in truncatedIndices || m.text.length <= maxChars) m
            else m.copy(text = truncate(m.text, maxChars, m.toolCallId))
        }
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
        imagePressure: ImagePressure = ImagePressure.NONE,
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
        ).map(Steering::forModel)
    }

    private fun truncate(text: String, maxChars: Int, toolCallId: String?): String {
        val recovery = toolCallId?.let { " Use read_tool_output with tool_call_id=${kotlinx.serialization.json.JsonPrimitive(it)} and offset/limit to retrieve omitted text." }.orEmpty()
        val marker = "\n[truncated ${text.length - maxChars} chars of tool output.$recovery]\n"
        val keep = ((maxChars - marker.length) / 2).coerceAtLeast(64)
        return text.take(keep) + marker + text.takeLast(keep)
    }
}

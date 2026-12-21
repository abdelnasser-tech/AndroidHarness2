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
     * older conversation. Every image in the newest tool batch is additionally
     * retained for the next request so a fresh inspection is never silently dropped.
     */
    const val MAX_CONTEXT_IMAGES = 2

    /**
     * Cache-prefix stability: truncation and image eviction rewrite deep
     * history, and every byte after the rewrite misses the provider prompt
     * cache. A sliding boundary rewrites one more old message every round,
     * so the whole tail re-bills uncached every round. Instead the boundary
     * only moves in batches: between step boundaries the model-facing
     * history is append-only and byte-identical, so the cached prefix hits.
     * Tradeoff: up to [TRUNCATION_STEP]-1 extra stale tool dumps and
     * [IMAGE_STEP]-1 extra older images stay in context, bounded by the
     * hard caps below so context cannot grow without limit.
     */
    const val TRUNCATION_STEP = 10
    const val IMAGE_STEP = 4

    /** Hard cap on chars of stale-but-not-yet-truncated tool output kept full. */
    const val MAX_STALE_FULL_CHARS = 400_000

    /** Hard cap on base64 chars of older images kept beyond [MAX_CONTEXT_IMAGES]. */
    const val MAX_OLDER_IMAGE_CHARS = 2_000_000

    fun shrinkToolResults(
        history: List<ChatMessage>,
        recentFull: Int = RECENT_FULL_TOOLS,
        maxChars: Int = STALE_TOOL_CHARS,
        maxImages: Int = MAX_CONTEXT_IMAGES,
    ): List<ChatMessage> {
        val toolIndices = history.indices.filter { history[it].role == Role.TOOL }
        // Stepped boundary: only truncate the oldest stale results in whole
        // batches of TRUNCATION_STEP. The remainder (0..STEP-1) stay full
        // until the next boundary, keeping earlier bytes stable.
        val staleCount = (toolIndices.size - recentFull).coerceAtLeast(0)
        var truncateCount = (staleCount / TRUNCATION_STEP) * TRUNCATION_STEP
        // Hard cap: huge dumps cannot accumulate just to preserve the prefix.
        // Still batch-wise, so a cap crossing rewrites once, not every round.
        fun staleFullChars(from: Int): Long =
            toolIndices.drop(from).take(staleCount - from)
                .sumOf { history[it].text.length.toLong() }
        while (truncateCount < staleCount && staleFullChars(truncateCount) > MAX_STALE_FULL_CHARS) {
            truncateCount = minOf(staleCount, truncateCount + TRUNCATION_STEP)
        }
        val truncatedIndices = toolIndices.take(truncateCount).toSet()
        val keepFull = toolIndices.filter { it !in truncatedIndices }.toSet()
        // Every image in the latest tool batch must reach the very next model
        // request. The normal image budget applies to older context only.
        val latestAssistant = history.indexOfLast { it.role == Role.ASSISTANT && it.toolCallId == null }
        val freshToolIds = history.getOrNull(latestAssistant)
            ?.toolCalls.orEmpty().mapTo(hashSetOf()) { it.id }

        // The photos the user just sent are the point of this request: all of
        // them go out, however many there are. The budget covers older turns only.
        val latestUser = history.indexOfLast { it.role == Role.USER }

        // Stepped image eviction: count older (non-exempt) images, evict
        // only whole batches of IMAGE_STEP beyond the quota, bounded by a
        // byte cap. Between boundaries no older image is newly evicted, so
        // deep history bytes stay identical across rounds.
        val olderImageCount = history.indices.sumOf { index ->
            val m = history[index]
            val exempt = index == latestUser ||
                (m.role == Role.TOOL && m.toolCallId in freshToolIds)
            if (exempt) 0 else m.imageData.size
        }
        val imageExcess = (olderImageCount - maxImages).coerceAtLeast(0)
        // An explicit zero budget (images off) evicts immediately, no stepping.
        var evictImages = if (maxImages == 0) imageExcess else (imageExcess / IMAGE_STEP) * IMAGE_STEP
        val olderImageChars = history.indices.sumOf { index ->
            val m = history[index]
            val exempt = index == latestUser ||
                (m.role == Role.TOOL && m.toolCallId in freshToolIds)
            if (exempt) 0L else m.imageData.sumOf { it.base64.length.toLong() }
        }
        if (olderImageChars > MAX_OLDER_IMAGE_CHARS && imageExcess > evictImages) {
            // Byte cap crossed: evict down to quota in one batch rewrite.
            evictImages = imageExcess
        }
        val effectiveMaxImages = maxImages + (imageExcess - evictImages)

        // Count all images across the conversation from newest to oldest
        var keptImages = 0
        val withEvictedImages = history.indices.reversed().map { index ->
            val m = history[index]
            if (m.imageData.isEmpty()) {
                imageContextState(m, emptyList(), "attachment_unavailable", "No image bytes are included in this request. Saved metadata is listed separately and is not visual evidence.")
            } else if (index == latestUser) {
                keptImages += m.imageData.size
                imageContextState(m, m.imageData, "not_in_current_context", "")
            } else if (m.role == Role.TOOL && m.toolCallId in freshToolIds) {
                keptImages += m.imageData.size
                imageContextState(m, m.imageData, "not_in_current_context", "")
            } else {
                val availableQuota = (effectiveMaxImages - keptImages).coerceAtLeast(0)
                if (availableQuota >= m.imageData.size) {
                    keptImages += m.imageData.size
                    imageContextState(m, m.imageData, "not_in_current_context", "")
                } else if (availableQuota > 0) {
                    val keptSlice = m.imageData.takeLast(availableQuota)
                    keptImages += availableQuota
                    imageContextState(m, keptSlice, "not_in_current_context", "Some attachments are omitted from this request's older-image budget. Saved image files were not deleted; request the image_id again if needed.")
                } else {
                    // All image quota exhausted: strip base64 payloads for older turns
                    imageContextState(m, emptyList(), "not_in_current_context", "This older attachment is omitted from the current request only. Its saved image file was not deleted; request image_id again before making visual claims.")
                }
            }
        }.asReversed()

        return withEvictedImages.mapIndexed { i, m ->
            if (m.role != Role.TOOL || i in keepFull || m.text.length <= maxChars) m
            else m.copy(text = truncate(m.text, maxChars, m.toolCallId))
        }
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

    /**
     * Model-facing slice: last compaction summary plus everything after it,
     * with stale tool dumps truncated. The UI still sees the full transcript.
     */
    fun forModel(history: List<ChatMessage>): List<ChatMessage> {
        val lastSummary = history.indexOfLast {
            it.role == Role.SYSTEM && it.text.startsWith(AgentEngine.COMPACTION_PREFIX)
        }
        val sliced = if (lastSummary >= 0) history.subList(lastSummary, history.size) else history
        return shrinkToolResults(sliced).map(Steering::forModel)
    }

    private fun truncate(text: String, maxChars: Int, toolCallId: String?): String {
        val recovery = toolCallId?.let { " Use read_tool_output with tool_call_id=${kotlinx.serialization.json.JsonPrimitive(it)} and offset/limit to retrieve omitted text." }.orEmpty()
        val marker = "\n[truncated ${text.length - maxChars} chars of tool output.$recovery]\n"
        val keep = ((maxChars - marker.length) / 2).coerceAtLeast(64)
        return text.take(keep) + marker + text.takeLast(keep)
    }
}

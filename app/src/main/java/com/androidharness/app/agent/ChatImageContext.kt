package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ImageData
import com.androidharness.app.core.ImageRef
import com.androidharness.app.core.Role
import com.androidharness.app.tools.ChatImageInventory
import com.androidharness.app.tools.ChatImageSource

/**
 * Attach recent pictures actually shown in assistant messages to the
 * Chat request, as a deterministic replay over the whole history.
 *
 * The graft used to land only on the latest user message, in the
 * working copy only. Next turn that message reloaded from the DB
 * without the note or images while a new user message got the graft,
 * so history bytes changed at the previous user index every turn in
 * image-bearing Chat and the suffix behind it re-billed uncached
 * (ember cached $0.002/1M vs input $0.07/1M).
 *
 * Now every real user message is grafted from the history strictly
 * before it, so appending turns never changes an earlier graft:
 * candidate selection, the note, and the dedupe set are all functions
 * of the message's own prefix. A source is grafted at most once per
 * chat (first user message that could take it), which bounds the
 * total grafted images to distinct shown pictures instead of two
 * fresh duplicates per turn, and a source whose load failed gets
 * its failure note once, on that message, not repeated on every
 * later user message. Replay reconstructs the graft through
 * ImageStore's GraftRemoteMemo, which freezes the first encoded
 * outcome (bytes or failure) per URL, so load flips cannot rewrite
 * sent history within a process. A restart or memo eviction can
 * still flip an outcome; only persisted graft state could freeze
 * that.
 *
 * Grafted images carry a working-copy ref with origin
 * "chat_context" (never persisted: the DB row keeps the user's own
 * text and uploads). The ref is the eviction identity
 * ContextHygiene stamps and CachePrefixLogger persists, so a
 * fold-evicted graft replays its eviction next turn instead of
 * resurrecting, exactly like a user upload. ChatImageInventory
 * skips these refs; the original shown image is still in history
 * under its real provenance.
 */
internal object ChatImageContext {
    /** Origin marker for grafted refs; see class doc. */
    const val ORIGIN = "chat_context"

    suspend fun attach(
        history: List<ChatMessage>,
        resolve: (ImageRef) -> ImageData? = { null },
        load: suspend (String) -> ImageData?,
    ): List<ChatMessage> {
        // Newest-first inventory of the prefix processed so far,
        // maintained incrementally: merging one message's sources in
        // front and re-applying distinct/take is the same list
        // ChatImageInventory.from(prefix) returns, without rescanning
        // the prefix for every user message.
        var inventory: List<ChatImageSource> = emptyList()
        val attempted = HashSet<String>()
        var changed = false
        val result = history.map { message ->
            val grafted = if (isGraftTarget(message)) {
                graft(message, inventory, attempted, resolve, load)
            } else null
            inventory = (ChatImageInventory.from(listOf(message)) + inventory)
                .distinctBy { it.id }.take(20)
            if (grafted == null) message else {
                changed = true
                grafted
            }
        }
        return if (changed) result else history
    }

    /** Real user turns only: steering and ephemeral tail messages are not history the user wrote. */
    private fun isGraftTarget(message: ChatMessage): Boolean =
        message.role == Role.USER && !message.ephemeral && !Steering.isSteering(message)

    private suspend fun graft(
        message: ChatMessage,
        inventory: List<ChatImageSource>,
        attempted: MutableSet<String>,
        resolve: (ImageRef) -> ImageData?,
        load: suspend (String) -> ImageData?,
    ): ChatMessage? {
        val available = (ContextHygiene.MAX_CONTEXT_IMAGES - message.imageData.size)
            .coerceAtLeast(0)
        if (available == 0) return null
        val candidates = inventory
            .filter { it.displayRole != "user" }.take(available)
            .filter { it.id !in attempted }
        if (candidates.isEmpty()) return null
        // Mark before loading: success or failure, this decision is
        // part of the sent prefix and must replay identically.
        candidates.forEach { attempted += it.id }
        val found = candidates.mapNotNull { source ->
            val data = when (source) {
                is ChatImageSource.Remote -> load(source.url)
                is ChatImageSource.Stored -> resolve(source.ref)
            }
            data?.let { source to it }
        }
        val note = if (found.isEmpty()) {
            "[Pictures shown earlier could not be loaded for visual inspection.]"
        } else {
            "[Images attached for context are pictures shown earlier in this chat, in this exact attachment order: " +
                found.joinToString { (source, _) ->
                    "image_id=${source.id}, caption=${source.label}, url=" +
                        ((source as? ChatImageSource.Remote)?.url
                            ?: (source as? ChatImageSource.Stored)?.ref?.sourceUrl.orEmpty())
                } +
                ". They are not new user uploads. Other listed images are not implicitly attached; inspect their image_id if needed.]"
        }
        return message.copy(
            text = message.text + "\n\n" + note,
            images = message.images + found.map { (source, data) -> graftRef(source, data) },
            imageData = message.imageData + found.map { it.second },
        )
    }

    private fun graftRef(source: ChatImageSource, data: ImageData): ImageRef =
        when (source) {
            is ChatImageSource.Stored -> source.ref.copy(
                imageId = source.ref.imageId ?: source.id,
                caption = source.ref.caption ?: source.label,
                origin = ORIGIN,
            )
            is ChatImageSource.Remote -> ImageRef(
                name = "chat-context-" + source.id,
                mime = data.mime,
                imageId = source.id,
                sourceUrl = source.url,
                caption = source.label,
                origin = ORIGIN,
            )
        }
}

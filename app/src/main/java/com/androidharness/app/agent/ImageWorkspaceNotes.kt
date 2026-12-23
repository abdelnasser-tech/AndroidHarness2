package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ImageRef
import com.androidharness.app.core.Role

/**
 * Tells the model where Code mode put the full-size copy of each attached image. A model that
 * can see images is told to read the picture directly and use the file only for processing; a
 * text-only model is pointed at the on-device view_image_ocr tool instead. The note rides only in
 * the model's copy of the message; the chat bubble never shows it.
 *
 * Duplicate refs (the same attachment recorded twice) produce one note.
 * An attachment whose bytes are not in this request, evicted by
 * ContextHygiene (its ref carries the eviction stamp) or unresolved when
 * the message was prepared, gets a stable unavailable note instead of
 * the workspace note, so the model never describes an image it cannot
 * see. The wording depends only on the ref, never on why the bytes are
 * missing or which model is active, so re-deriving the note each turn
 * keeps history bytes identical. Where only some bytes are missing and
 * the refs do not say which, one generic unavailable note is added and
 * the per-image workspace notes keep their conditional wording.
 */
object ImageWorkspaceNotes {

    /**
     * One wording for every model: the note is re-derived from the DB row
     * each turn, so a vision-capable and a text-only model must produce
     * identical history bytes or switching models rewrites deep history.
     * [modelSeesImages] is kept for call-site compatibility and ignored.
     */
    fun note(name: String, path: String, modelSeesImages: Boolean): String =
        "[Attached image $name is included directly in this message when its image content is visible to you, and is also saved in the workspace at $path. " +
            "If you can see the image, use it directly and do not call read_file or another text reader on the workspace copy to view it. " +
            "If it is not visible, call read_image with this path to attach it for vision, or view_image_ocr only for OCR text. " +
            "Use the file itself only to edit, convert or pass it to another tool.]"

    /**
     * Stable note for an attachment whose bytes are not included in this
     * request. Points at the workspace copy and OCR when there is one,
     * else at re-requesting or re-attaching the image.
     */
    fun unavailableNote(name: String, path: String?, imageId: String?): String {
        val recovery = when {
            !path.isNullOrBlank() ->
                "A full-size copy is saved in the workspace at $path; call view_image_ocr with this path to read its text, " +
                    "or use the file itself to edit, convert or pass it to another tool."
            !imageId.isNullOrBlank() ->
                "Request image_id $imageId again or ask the user to re-attach it before making visual claims."
            else -> "Ask the user to re-attach it before making visual claims."
        }
        return "[Attached image $name is not included in this request: its image bytes are unavailable here, " +
            "so do not describe it as if visible. $recovery]"
    }

    /** One generic note when some bytes are missing but no ref says which. */
    const val SOME_UNAVAILABLE_NOTE =
        "[Some attached images in this message are not included in this request: their image bytes are " +
            "unavailable here. Do not describe an image you cannot see; use any workspace path noted in this " +
            "message with view_image_ocr, or ask the user to re-attach the image.]"

    fun annotate(messages: List<ChatMessage>, modelSeesImages: Boolean): List<ChatMessage> = messages.map { m ->
        if (m.role != Role.USER || m.images.isEmpty()) return@map m
        val refs = dedupeRefs(m.images)
        val missing = (refs.size - m.imageData.size).coerceAtLeast(0)
        val stamped = refs.count { it.evictedBase64Chars != null }
        // Stamps name the evicted refs only while at least that many
        // bytes are actually missing; a rehydrated copy carries full
        // data and its stamps are stale. With no bytes at all every ref
        // is unresolved, stamped or not. Anything in between is a
        // partial loss the refs cannot attribute to a specific image.
        val unavailable: (ImageRef) -> Boolean = when {
            missing == 0 -> ({ false })
            m.imageData.isEmpty() -> ({ true })
            stamped in 1..missing -> ({ it.evictedBase64Chars != null })
            else -> ({ false })
        }
        // Exact stamp attribution needs stamped == missing; any other
        // split leaves some loss unattributed to a specific ref.
        val partialUnknown = missing > 0 && m.imageData.isNotEmpty() && stamped != missing

        // Normalize any legacy attached-image note wording before
        // re-deriving: stacked old and new notes rewrite deep history
        // on restart. Desired notes are re-added once, at the end.
        var text = m.text
        val notes = mutableListOf<String>()
        for (ref in refs) {
            val name = ref.caption?.takeIf { it.isNotBlank() }
                ?: ref.name.takeIf { it.isNotBlank() } ?: "image"
            val path = ref.workspacePath?.takeIf { it.isNotBlank() }
            val workspaceNote = path?.let { note(name, it, modelSeesImages) }
            val missingNote = unavailableNote(name, path, ref.imageId?.takeIf { it.isNotBlank() })
            val desired = if (unavailable(ref)) missingNote else workspaceNote
            // A copy annotated before eviction (or before the bytes
            // resolved) carries the other wording; swap it in place
            // instead of stacking both notes on the same image.
            val stale = if (unavailable(ref)) workspaceNote else missingNote
            if (stale != null && text.contains(stale) &&
                (desired == null || !text.contains(desired))) {
                text = if (desired != null) text.replace(stale, desired)
                    else text.replace(stale, "").replace(Regex("\n{3,}"), "\n\n").trimEnd('\n')
            }
            if (desired != null) notes += desired
        }
        if (partialUnknown) notes += SOME_UNAVAILABLE_NOTE
        else if (text.contains(SOME_UNAVAILABLE_NOTE)) {
            text = text.replace(SOME_UNAVAILABLE_NOTE, "").replace(Regex("\n{3,}"), "\n\n").trimEnd('\n')
        }
        // Strip legacy attached-image notes that are not a current
        // desired note, so old wording cannot stack with new wording.
        val known = notes.toSet() + SOME_UNAVAILABLE_NOTE
        text = Regex("""\n*\[Attached image [^\]]*\]""").replace(text) { match ->
            val noteText = match.value.trimStart('\n')
            if (noteText in known) match.value else ""
        }.replace(Regex("\n{3,}"), "\n\n").trimEnd('\n')
        val fresh = notes.distinct().filterNot { text.contains(it) }
        if (fresh.isEmpty()) {
            if (text == m.text) m else m.copy(text = text)
        } else {
            m.copy(text = if (text.isBlank()) fresh.joinToString("\n")
                else text + "\n\n" + fresh.joinToString("\n"))
        }
    }

    /**
     * [annotate] after clamping each annotated message's text to the
     * storage form first. Without the clamp, a user message near the
     * persisted-field cap carries its notes past the cap in the working
     * copy, so the DB reload (clamped, notes cut or never derived from
     * the same base text) differs from what the model already saw.
     * Clamping first makes the base text byte-identical to the DB row
     * and the notes always survive after it. Messages annotate would
     * not touch are returned unchanged.
     */
    fun clampThenAnnotate(
        messages: List<ChatMessage>,
        modelSeesImages: Boolean,
        maxTextChars: Int = com.androidharness.app.data.MAX_PERSISTED_FIELD_CHARS,
    ): List<ChatMessage> = annotate(messages.map { m ->
        if (m.role != Role.USER || m.images.isEmpty()) m
        else m.copy(text = com.androidharness.app.data.clampForStorage(m.text, maxTextChars))
    }, modelSeesImages)

    /**
     * One ref per attachment: duplicates keyed by image id, else
     * workspace path, else name and caption collapse into the first
     * occurrence, keeping any path, caption, or eviction stamp a later
     * duplicate carries that the first lacks.
     */
    private fun dedupeRefs(refs: List<ImageRef>): List<ImageRef> {
        val byKey = LinkedHashMap<String, ImageRef>()
        for (ref in refs) {
            val key = ref.imageId?.takeIf { it.isNotBlank() }?.let { "id:$it" }
                ?: ref.workspacePath?.takeIf { it.isNotBlank() }?.let { "path:$it" }
                ?: "name:${ref.name}\u0000${ref.caption.orEmpty()}"
            val existing = byKey[key]
            byKey[key] = if (existing == null) ref else existing.copy(
                caption = existing.caption ?: ref.caption,
                workspacePath = existing.workspacePath ?: ref.workspacePath,
                evictedBase64Chars = existing.evictedBase64Chars ?: ref.evictedBase64Chars,
            )
        }
        return byKey.values.toList()
    }
}

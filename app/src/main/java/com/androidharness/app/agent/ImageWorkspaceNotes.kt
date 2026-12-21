package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role

/**
 * Tells the model where Code mode put the full-size copy of each attached image. A model that
 * can see images is told to read the picture directly and use the file only for processing; a
 * text-only model is pointed at the on-device view_image_ocr tool instead. The note rides only in
 * the model's copy of the message; the chat bubble never shows it.
 */
object ImageWorkspaceNotes {

    /**
     * One wording for every model: the note is re-derived from the DB row
     * each turn, so a vision-capable and a text-only model must produce
     * identical history bytes or switching models rewrites deep history.
     * [modelSeesImages] is kept for call-site compatibility and ignored.
     */
    fun note(name: String, path: String, modelSeesImages: Boolean): String =
        "[Attached image $name is also saved in the workspace at $path. If the image itself is visible to you, read it directly; " +
            "if it is not, call view_image_ocr with this path to read its text. Use the file itself only to edit, convert or pass it to another tool.]"

    fun annotate(messages: List<ChatMessage>, modelSeesImages: Boolean): List<ChatMessage> = messages.map { m ->
        if (m.role != Role.USER) return@map m
        val notes = m.images.mapNotNull { ref ->
            ref.workspacePath?.takeIf { it.isNotBlank() }?.let { note(ref.caption ?: ref.name, it, modelSeesImages) }
        }.filterNot { m.text.contains(it) }
        if (notes.isEmpty()) m
        else m.copy(text = if (m.text.isBlank()) notes.joinToString("\n") else m.text + "\n\n" + notes.joinToString("\n"))
    }
}

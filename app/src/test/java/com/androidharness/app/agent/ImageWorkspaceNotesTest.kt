package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ImageData
import com.androidharness.app.core.ImageRef
import com.androidharness.app.core.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageWorkspaceNotesTest {

    private val saved = ImageRef("img-1.jpg", "image/jpeg", caption = "proof.png",
        workspacePath = ".harness/attachments/1125-1432-ab12cd34-proof.png")
    private val visible = listOf(ImageData("image/jpeg", "bytes"))

    @Test
    fun userImageWithWorkspaceCopyGetsItsPathAfterTheText() {
        val out = ImageWorkspaceNotes.annotate(listOf(ChatMessage(Role.USER, "check this", images = listOf(saved), imageData = visible)), modelSeesImages = true).single()
        assertTrue(out.text.startsWith("check this\n\n"))
        assertTrue(out.text.contains(".harness/attachments/1125-1432-ab12cd34-proof.png"))
        assertTrue(out.text.contains("proof.png"))
    }

    @Test
    fun imageOnlyMessageIsJustTheNote() {
        val out = ImageWorkspaceNotes.annotate(listOf(ChatMessage(Role.USER, images = listOf(saved), imageData = visible)), modelSeesImages = true).single()
        assertEquals(ImageWorkspaceNotes.note("proof.png", saved.workspacePath!!, modelSeesImages = true), out.text)
    }

    @Test
    fun imagesWithoutACopyAndOtherRolesStayUntouched() {
        // Bytes resolved and visible, no workspace copy: nothing to note.
        val plain = ChatMessage(Role.USER, "hi", images = listOf(ImageRef("a.jpg", "image/jpeg")),
            imageData = listOf(ImageData("image/jpeg", "bytes")))
        val tool = ChatMessage(Role.TOOL, "result", images = listOf(saved))
        assertEquals(listOf(plain, tool), ImageWorkspaceNotes.annotate(listOf(plain, tool), modelSeesImages = false))
    }

    @Test
    fun duplicateRefsAndNotesCollapseToOneNote() {
        val out = ImageWorkspaceNotes.annotate(listOf(ChatMessage(Role.USER, "x",
            images = listOf(saved, saved.copy(), saved.copy(imageId = "other-id")),
            imageData = listOf(ImageData("image/jpeg", "bytes"), ImageData("image/jpeg", "bytes")))),
            modelSeesImages = true).single()
        val note = ImageWorkspaceNotes.note("proof.png", saved.workspacePath!!, modelSeesImages = true)
        assertEquals("x\n\n$note", out.text)
    }

    @Test
    fun evictedAttachmentGetsStableUnavailableNoteWithWorkspaceRecovery() {
        val evicted = saved.copy(evictedBase64Chars = 1234)
        val kept = ImageRef("kept.jpg", "image/jpeg", workspacePath = ".harness/attachments/kept.jpg")
        val out = ImageWorkspaceNotes.annotate(listOf(ChatMessage(Role.USER, "compare",
            images = listOf(evicted, kept),
            imageData = listOf(ImageData("image/jpeg", "kept-bytes")))), modelSeesImages = true).single()
        assertTrue(out.text.contains(ImageWorkspaceNotes.unavailableNote(
            "proof.png", saved.workspacePath, null)))
        assertTrue(out.text.contains("not included in this request"))
        assertTrue(out.text.contains("view_image_ocr"))
        // The kept image keeps its conditional workspace note, and the
        // evicted one does not also claim to be visible.
        assertTrue(out.text.contains(ImageWorkspaceNotes.note("kept.jpg", kept.workspacePath!!, true)))
        assertFalse(out.text.contains(ImageWorkspaceNotes.note("proof.png", saved.workspacePath!!, true)))
        // Idempotent, and the same bytes for a text-only model.
        assertEquals(out, ImageWorkspaceNotes.annotate(listOf(out), modelSeesImages = false).single())
    }

    @Test
    fun unresolvedAttachmentWithoutACopyGetsUnavailableNote() {
        val plain = ChatMessage(Role.USER, "hi", images = listOf(
            ImageRef("a.jpg", "image/jpeg", imageId = "img_a")))
        val out = ImageWorkspaceNotes.annotate(listOf(plain), modelSeesImages = true).single()
        assertEquals("hi\n\n" + ImageWorkspaceNotes.unavailableNote("a.jpg", null, "img_a"), out.text)
        assertTrue(out.text.contains("image_id img_a"))
        assertEquals(out, ImageWorkspaceNotes.annotate(listOf(out), modelSeesImages = true).single())
        // Once the bytes resolve, re-annotating the same copy drops the
        // unavailable note instead of leaving a false claim behind.
        val resolved = out.copy(imageData = listOf(ImageData("image/jpeg", "bytes")))
        assertEquals("hi", ImageWorkspaceNotes.annotate(listOf(resolved), modelSeesImages = true).single().text)
    }

    @Test
    fun partialLossWithoutStampsGetsOneGenericUnavailableNote() {
        val other = ImageRef("b.jpg", "image/jpeg")
        val out = ImageWorkspaceNotes.annotate(listOf(ChatMessage(Role.USER, "two pics",
            images = listOf(saved, other),
            imageData = listOf(ImageData("image/jpeg", "one")))), modelSeesImages = true).single()
        assertTrue(out.text.contains(ImageWorkspaceNotes.SOME_UNAVAILABLE_NOTE))
        assertEquals(1, out.text.split(ImageWorkspaceNotes.SOME_UNAVAILABLE_NOTE).size - 1)
        assertEquals(out, ImageWorkspaceNotes.annotate(listOf(out), modelSeesImages = true).single())
        // One stamped eviction plus one unattributed loss: the stamped
        // ref gets its unavailable note and the generic note covers the
        // loss no ref names.
        val mixed = ImageWorkspaceNotes.annotate(listOf(ChatMessage(Role.USER, "three pics",
            images = listOf(saved.copy(evictedBase64Chars = 9), other,
                ImageRef("c.jpg", "image/jpeg")),
            imageData = listOf(ImageData("image/jpeg", "one")))), modelSeesImages = true).single()
        assertTrue(mixed.text.contains(ImageWorkspaceNotes.unavailableNote("proof.png", saved.workspacePath, null)))
        assertTrue(mixed.text.contains(ImageWorkspaceNotes.SOME_UNAVAILABLE_NOTE))
    }

    @Test
    fun workspaceNoteSwapsToUnavailableAfterEviction() {
        val annotated = ImageWorkspaceNotes.annotate(listOf(ChatMessage(Role.USER, "x",
            images = listOf(saved), imageData = listOf(ImageData("image/jpeg", "bytes")))),
            modelSeesImages = true).single()
        val evictedCopy = annotated.copy(
            images = listOf(saved.copy(evictedBase64Chars = 5)), imageData = emptyList())
        val out = ImageWorkspaceNotes.annotate(listOf(evictedCopy), modelSeesImages = true).single()
        assertFalse(out.text.contains(ImageWorkspaceNotes.note("proof.png", saved.workspacePath!!, true)))
        assertTrue(out.text.contains(ImageWorkspaceNotes.unavailableNote("proof.png", saved.workspacePath, null)))
    }

    @Test
    fun clampThenAnnotateKeepsNotesAfterTheStorageClamp() {
        val huge = ChatMessage(Role.USER, "x".repeat(100), images = listOf(saved),
            imageData = listOf(ImageData("image/jpeg", "bytes")))
        val plain = ChatMessage(Role.USER, "y".repeat(100))
        val out = ImageWorkspaceNotes.clampThenAnnotate(listOf(huge, plain),
            modelSeesImages = true, maxTextChars = 10)
        assertTrue(out[0].text.startsWith("x".repeat(10) + "\n[truncated for storage safety]"))
        assertTrue(out[0].text.endsWith(
            ImageWorkspaceNotes.note("proof.png", saved.workspacePath!!, true)))
        // Messages with nothing to annotate are not clamped here.
        assertEquals(plain, out[1])
    }

    @Test
    fun annotatingTwiceDoesNotRepeatTheNote() {
        val once = ImageWorkspaceNotes.annotate(listOf(ChatMessage(Role.USER, "x", images = listOf(saved), imageData = visible)), modelSeesImages = false)
        assertEquals(once, ImageWorkspaceNotes.annotate(once, modelSeesImages = false))
    }

    @Test
    fun visionModelIsToldToReadTheImageNotToRunOcr() {
        val out = ImageWorkspaceNotes.annotate(listOf(ChatMessage(Role.USER, "x", images = listOf(saved), imageData = visible)), modelSeesImages = true).single()
        assertTrue(out.text.contains("included directly in this message"))
        assertTrue(out.text.contains("do not call read_file"))
        assertTrue(out.text.contains("view_image_ocr"))
        assertFalse(out.text.contains("tesseract"))
    }

    @Test
    fun textOnlyModelIsPointedAtTheOcrTool() {
        val out = ImageWorkspaceNotes.annotate(listOf(ChatMessage(Role.USER, "x", images = listOf(saved), imageData = visible)), modelSeesImages = false).single()
        assertTrue(out.text.contains("included directly in this message"))
        assertTrue(out.text.contains("do not call read_file"))
        assertTrue(out.text.contains("view_image_ocr"))
    }
}

package com.androidharness.app.ui.chat.components

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for #127: Yandex suggestions vanished between words and
 * clipboard shortcut commits were lost because a stale caller value, seen
 * during a recomposition between an IME commit and the caller mirror,
 * was pushed back into the field and cleared its composing region. The
 * composer fields run on the legacy value/onValueChange path the Edit
 * message field uses, where Yandex shortcuts work on device.
 */
class ComposerValueSyncTest {
    private fun value(text: String, cursor: Int = text.length, composition: TextRange? = null) =
        TextFieldValue(text, TextRange(cursor), composition)

    @Test fun `stale caller value after an IME commit is not an external edit`() {
        val sync = ComposerValueSync(value(""))
        // Typing "H": field edit flows out, caller mirrors it back.
        assertTrue(sync.onFieldValue(value("H", composition = TextRange(0, 1))))
        assertFalse(sync.onCallerValue(value("H")))
        // Suggestion commit "How ": snapshotFlow has not delivered yet, so a
        // recomposition still sees the stale caller value "H". It must not be
        // pushed into the field over the commit.
        assertFalse(sync.onCallerValue(value("H")))
        // Delivery lands, caller mirrors the commit, still no push back.
        assertTrue(sync.onFieldValue(value("How ")))
        assertFalse(sync.onCallerValue(value("How ")))
    }

    @Test fun `clipboard shortcut commit survives stale recompositions`() {
        val sync = ComposerValueSync(value("Osm", composition = TextRange(0, 3)))
        assertFalse(sync.onCallerValue(value("Osm")))
        // Yandex clipboard shortcut commits a long expansion in one edit.
        val expanded = value("Osmosis and diffusion notes")
        assertFalse(sync.onCallerValue(value("Osm")))
        assertTrue(sync.onFieldValue(expanded))
        assertFalse(sync.onCallerValue(expanded))
    }

    @Test fun `composition only changes are not echoed to the caller`() {
        val sync = ComposerValueSync(value("How "))
        assertFalse(sync.onFieldValue(value("How ", composition = TextRange(4, 4))))
        assertFalse(sync.onFieldValue(value("How ", composition = null)))
        // Next word typing still flows out normally.
        assertTrue(sync.onFieldValue(value("How a", composition = TextRange(4, 5))))
    }

    @Test fun `genuine external edits are pushed in exactly once`() {
        val sync = ComposerValueSync(value("hello"))
        // Clear after send.
        assertTrue(sync.onCallerValue(value("")))
        assertFalse(sync.onCallerValue(value("")))
        // The field echo of that edit is not sent back to the caller.
        assertFalse(sync.onFieldValue(value("")))
        // Voice insert / slash pick.
        assertTrue(sync.onCallerValue(value("/compact")))
        assertFalse(sync.onFieldValue(value("/compact")))
    }

    @Test fun `external selection move is pushed, echo is not`() {
        val sync = ComposerValueSync(value("hello", cursor = 5))
        assertTrue(sync.onCallerValue(value("hello", cursor = 0)))
        assertFalse(sync.onFieldValue(value("hello", cursor = 0)))
        assertFalse(sync.onCallerValue(value("hello", cursor = 0)))
    }

    @Test fun `glide commits survive stale recompositions between words`() {
        val sync = ComposerValueSync(value(""))
        // Glide "How": composition grows, then commit plus trailing space.
        assertTrue(sync.onFieldValue(value("Ho", composition = TextRange(0, 2))))
        assertFalse(sync.onCallerValue(value("Ho")))
        assertTrue(sync.onFieldValue(value("How ")))
        // Stale caller still at "Ho" during the next glide must not rewind.
        assertFalse(sync.onCallerValue(value("Ho")))
        assertFalse(sync.onCallerValue(value("How ")))
        // Glide "are" and commit; same stale pattern again.
        assertTrue(sync.onFieldValue(value("How are", composition = TextRange(4, 7))))
        assertFalse(sync.onCallerValue(value("How ")))
        assertTrue(sync.onFieldValue(value("How are ")))
        assertFalse(sync.onCallerValue(value("How are")))
        assertFalse(sync.onCallerValue(value("How are ")))
    }

    @Test fun `clear after send to the initial empty value is an external edit`() {
        val sync = ComposerValueSync(value(""))
        assertTrue(sync.onFieldValue(value("hello")))
        assertFalse(sync.onCallerValue(value("hello")))
        // The initial empty text was never a pending echo, so clearing to
        // it after send must reach the field.
        assertTrue(sync.onCallerValue(value("")))
        assertFalse(sync.onFieldValue(value("")))
    }

    @Test fun `genuine revert to an already echoed text is an external edit`() {
        val sync = ComposerValueSync(value(""))
        assertTrue(sync.onFieldValue(value("How")))
        assertFalse(sync.onCallerValue(value("How")))
        assertTrue(sync.onFieldValue(value("How are")))
        assertFalse(sync.onCallerValue(value("How are")))
        // Echo of "How" was already consumed; caller setting it again is
        // a real edit (undo, repeat pick), not a lagging echo.
        assertTrue(sync.onCallerValue(value("How")))
    }

    @Test fun `shortcut commit replacing composing word survives batch delete`() {
        val sync = ComposerValueSync(value(""))
        assertTrue(sync.onFieldValue(value("Osm", composition = TextRange(0, 3))))
        assertFalse(sync.onCallerValue(value("Osm")))
        // Yandex batch: deleteSurroundingText then commitText(long).
        assertTrue(sync.onFieldValue(value("")))
        assertFalse(sync.onCallerValue(value("Osm")))
        val expanded = value("Create a USMLE Step 1 illustration.\nTopic:")
        assertTrue(sync.onFieldValue(expanded))
        assertFalse(sync.onCallerValue(value("")))
        assertFalse(sync.onCallerValue(expanded))
    }

    @Test fun `shortcut commit as composing text then finish survives`() {
        val sync = ComposerValueSync(value("Osm", composition = TextRange(0, 3)))
        assertFalse(sync.onCallerValue(value("Osm")))
        val expanded = "Create a USMLE Step 1 illustration."
        assertTrue(sync.onFieldValue(value(expanded, composition = TextRange(0, expanded.length))))
        assertFalse(sync.onCallerValue(value("Osm")))
        assertFalse(sync.onCallerValue(value(expanded)))
        // finishComposingText is composition-only, never pushed back.
        assertFalse(sync.onFieldValue(value(expanded)))
    }

    @Test fun `echo with normalized selection is not an external edit`() {
        val sync = ComposerValueSync(value("Osm", composition = TextRange(0, 3)))
        assertFalse(sync.onCallerValue(value("Osm")))
        val expanded = "Create a USMLE Step 1 illustration."
        assertTrue(sync.onFieldValue(value(expanded)))
        // Caller echo with selection normalized to 0 must not rewind field.
        assertFalse(sync.onCallerValue(value(expanded, cursor = 0)))
    }

    @Test fun `no rich content acceptance under yandex so shortcut phrase is offered`() {
        // Advertising any-content acceptance makes Yandex fill the
        // suggestion strip with rich-content chips and never offer its
        // saved-clip shortcut phrase. Plain editor under Yandex only,
        // and no acceptance promised when the caller takes no images.
        assertFalse(composerRichContentEnabled(yandexIme = true, pasteImagesAvailable = true))
        assertTrue(composerRichContentEnabled(yandexIme = false, pasteImagesAvailable = true))
        assertFalse(composerRichContentEnabled(yandexIme = false, pasteImagesAvailable = false))
        assertFalse(composerRichContentEnabled(yandexIme = true, pasteImagesAvailable = false))
    }

    @Test fun `keyboard committed images attach only with rich acceptance on`() {
        // Gboard/Samsung committed images become attachments on the
        // legacy field through the commitContent wrapper. Under Yandex
        // rich acceptance is off and nothing is consumed, so the plain
        // session is untouched. Non-image content falls through.
        assertTrue(composerAcceptsCommittedContent("image/png", richContentEnabled = true))
        assertTrue(composerAcceptsCommittedContent("image/gif", richContentEnabled = true))
        assertTrue(composerAcceptsCommittedContent("image/*", richContentEnabled = true))
        assertFalse(composerAcceptsCommittedContent("image/png", richContentEnabled = false))
        assertFalse(composerAcceptsCommittedContent("text/plain", richContentEnabled = true))
        assertFalse(composerAcceptsCommittedContent("video/mp4", richContentEnabled = true))
        assertFalse(composerAcceptsCommittedContent(null, richContentEnabled = true))
        assertTrue(isComposerImageMime("image/webp"))
        assertFalse(isComposerImageMime("text/plain"))
        assertFalse(isComposerImageMime(null))
    }

    @Test fun `expanded editor does not echo composition only changes`() {
        val base = value("uyi", composition = TextRange(0, 3))
        assertFalse(editorValueChanged(base, value("uyi")))
        assertFalse(editorValueChanged(base, value("uyi", composition = TextRange(0, 3))))
        assertTrue(editorValueChanged(base, value("uyi ")))
        assertTrue(editorValueChanged(base, value("uyi", cursor = 1)))
    }

    @Test fun `yandex ime detection is package scoped`() {
        assertTrue(isYandexIme("ru.yandex.androidkeyboard/.YandexKeyboard"))
        assertTrue(isYandexIme("com.yandex.keyboard/.Ime"))
        assertFalse(isYandexIme("com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"))
        assertFalse(isYandexIme("com.samsung.android.honeyboard/.service.HoneyBoardService"))
        assertFalse(isYandexIme(null))
        assertFalse(isYandexIme(""))
        // "yandex" only in the class segment does not count.
        assertFalse(isYandexIme("com.example.ime/.YandexStyleService"))
    }
}

class YandexPlainEditorTest {
    @Test fun `yandex ime id detection`() {
        assertTrue(isYandexIme("ru.yandex.androidkeyboard/.YandexIME"))
        assertFalse(isYandexIme("com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"))
        assertFalse(isYandexIme(null))
        assertFalse(composerRichContentEnabled(yandexIme = true, pasteImagesAvailable = true))
        assertTrue(composerRichContentEnabled(yandexIme = false, pasteImagesAvailable = true))
    }

    @Test fun `plain input type clears suggestion suppressors and keeps multiline`() {
        val hostile = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_FILTER or
            android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            android.text.InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE or
            android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        val plain = yandexPlainTextInputType(hostile)
        assertEquals(
            android.text.InputType.TYPE_TEXT_VARIATION_NORMAL,
            plain and android.text.InputType.TYPE_MASK_VARIATION,
        )
        assertEquals(0, plain and android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        assertEquals(0, plain and android.text.InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE)
        assertTrue(plain and android.text.InputType.TYPE_TEXT_FLAG_AUTO_CORRECT != 0)
        assertTrue(plain and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0)
        assertTrue(plain and android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES != 0)
    }

    @Test fun `non text input type untouched`() {
        val number = android.text.InputType.TYPE_CLASS_NUMBER
        assertEquals(number, yandexPlainTextInputType(number))
    }

    @Test fun `plain ime options clear personalized learning and force ascii only`() {
        val hostile = android.view.inputmethod.EditorInfo.IME_ACTION_SEND or
            android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN or
            android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            android.view.inputmethod.EditorInfo.IME_FLAG_FORCE_ASCII
        val plain = yandexPlainImeOptions(hostile)
        assertEquals(
            android.view.inputmethod.EditorInfo.IME_ACTION_SEND,
            plain and android.view.inputmethod.EditorInfo.IME_MASK_ACTION,
        )
        assertTrue(plain and android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN != 0)
        assertEquals(0, plain and android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        assertEquals(0, plain and android.view.inputmethod.EditorInfo.IME_FLAG_FORCE_ASCII)
    }

    @Test fun `U+FFFC stripped selection remapped exact regression`() {
        val value = TextFieldValue("a\uFFFCb\uFEFFc", TextRange(4))
        val clean = sanitizeComposerValue(value)
        assertEquals("abc", clean.text)
        assertEquals(2, clean.selection.start)
    }

    @Test fun `one IME inset owner manifest adjustResize chat imePadding`() {
        // Video regression: adjustPan panned the whole window up while
        // the chat column also applied imePadding, teleporting the
        // composer 1428px in one frame and blanking the app above a
        // tall keyboard. adjustResize plus imePadding is the single
        // displacement owner; adjustPan must never come back.
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("stateHidden|adjustResize"))
        assertFalse(manifest.contains("adjustPan"))
        val chat = java.io.File(
            "src/main/java/com/androidharness/app/ui/chat/ChatScreen.kt").readText()
        assertEquals(1, Regex("\\.imePadding\\(\\)").findAll(chat).count())
        // Composer is in-flow below the list: no second composer-height
        // bottom reserve or fade band in glass mode.
        assertFalse(chat.contains("glassComposerHeight"))
        val composer = java.io.File(
            "src/main/java/com/androidharness/app/ui/chat/components/MessageComposer.kt").readText()
        assertFalse(
            composer.contains(".navigationBarsPadding()\n                    .imePadding()"))
    }
}

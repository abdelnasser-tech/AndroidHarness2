package com.androidharness.app.ui.chat.components

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for #127: Yandex suggestions vanished between words and
 * clipboard shortcut commits were lost because a stale caller value, seen
 * during a recomposition between an IME commit and the snapshotFlow
 * delivery, was pushed back into the field and cleared its composing region.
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

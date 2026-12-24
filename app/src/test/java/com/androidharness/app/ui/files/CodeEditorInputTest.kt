package com.androidharness.app.ui.files

import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Code-editing keyboard contract: suggestions/autocorrect/
 * capitalization must never mangle code, while IME composition
 * (normal variation, non-ASCII) stays intact.
 */
class CodeEditorInputTest {
    @Test fun inputTypePinsNoSuggestionsAndClearsAutocorrectFlags() {
        // Start from the worst case a library/keyboard could hand us:
        // autocorrect, autocomplete, and sentence capitalization on.
        val hostile = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_NORMAL or
            InputType.TYPE_TEXT_FLAG_AUTO_CORRECT or
            InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE or
            InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
            InputType.TYPE_TEXT_FLAG_CAP_WORDS or
            InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        val pinned = codeEditorInputType(hostile)
        assertEquals(InputType.TYPE_CLASS_TEXT, pinned and InputType.TYPE_MASK_CLASS)
        // Normal variation, never a password variation: composition
        // and clipboard behavior stay intact.
        assertEquals(InputType.TYPE_TEXT_VARIATION_NORMAL, pinned and InputType.TYPE_MASK_VARIATION)
        assertTrue(pinned and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
        assertTrue(pinned and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0)
        assertEquals(0, pinned and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        assertEquals(0, pinned and InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE)
        assertEquals(0, pinned and InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        assertEquals(0, pinned and InputType.TYPE_TEXT_FLAG_CAP_WORDS)
        assertEquals(0, pinned and InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)
    }

    @Test fun inputTypeIsIdempotentAndIgnoresIncomingClass() {
        val once = codeEditorInputType(0)
        assertEquals(once, codeEditorInputType(once))
        assertEquals(once, codeEditorInputType(InputType.TYPE_CLASS_NUMBER))
    }

    @Test fun imeOptionsAddNoPersonalizedLearningAndKeepTheRest() {
        val incoming = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        val pinned = codeEditorImeOptions(incoming)
        assertTrue(pinned and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
        assertTrue(pinned and EditorInfo.IME_FLAG_NO_FULLSCREEN != 0)
        assertTrue(pinned and EditorInfo.IME_FLAG_NO_EXTRACT_UI != 0)
        // Never force ASCII: non-ASCII code and CJK composition must work.
        assertEquals(0, pinned and EditorInfo.IME_FLAG_FORCE_ASCII)
        assertEquals(pinned, codeEditorImeOptions(pinned))
    }

    @Test fun composeCodeFieldsDisableAutocorrectAndCapitalization() {
        assertEquals(KeyboardCapitalization.None, CodeKeyboardOptions.capitalization)
        assertEquals(false, CodeKeyboardOptions.autoCorrectEnabled)
        // Plain text, not ASCII/password: non-ASCII search strings
        // type normally and this is never a secret field.
        assertEquals(KeyboardType.Text, CodeKeyboardOptions.keyboardType)
    }
}

package com.androidharness.app.ui.files

import android.content.Context
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import io.github.rosemoe.sora.widget.CodeEditor

/**
 * Keyboard contract for code editing. The Sora editor was instantiated
 * raw, so whatever EditorInfo the library (or a future version of it)
 * handed the IME was what Samsung/Yandex/Gboard acted on: nothing in
 * the app pinned suggestions/autocorrect/capitalization off for code,
 * and the surrounding Compose fields (find/replace, rename, globs)
 * used Compose defaults, which leave autocorrect on -- a keyboard
 * could "fix" a search string, a symbol name, or a glob before it
 * ever reached the editor.
 *
 * The sanitizers below are deliberately conservative about IME
 * composition: variation stays NORMAL (never a password variation,
 * which kills composition, clipboard suggestions, and some
 * keyboards' symbol rows), FORCE_ASCII is never set (non-ASCII code,
 * comments, and CJK composition must keep working), and unrelated
 * imeOptions bits the editor set (fullscreen/extract-ui handling,
 * action bits) pass through untouched. NO_PERSONALIZED_LEARNING is
 * added so keyboards do not learn code -- which may contain secrets
 * -- into their personal dictionaries.
 */
internal fun codeEditorInputType(inputType: Int): Int {
    // Rebuild from scratch rather than masking the incoming value:
    // class, variation, and every flag are pinned, so a library
    // change cannot leak autocorrect/capitalization back in.
    return InputType.TYPE_CLASS_TEXT or
        InputType.TYPE_TEXT_VARIATION_NORMAL or
        InputType.TYPE_TEXT_FLAG_MULTI_LINE or
        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
}

internal fun codeEditorImeOptions(imeOptions: Int): Int =
    imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING

/** Apply the code-editing contract to an EditorInfo in place. */
internal fun sanitizeEditorInfoForCode(info: EditorInfo) {
    info.inputType = codeEditorInputType(info.inputType)
    info.imeOptions = codeEditorImeOptions(info.imeOptions)
}

/**
 * Sora editor with the code-editing keyboard contract applied at the
 * EditorInfo boundary, the same belt-and-braces point the composer
 * uses for its Yandex sanitizer. The InputConnection itself is
 * Sora's, untouched, so composition behavior is unchanged.
 */
internal class CodeInputEditor(context: Context) : CodeEditor(context) {
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val connection = super.onCreateInputConnection(outAttrs)
        sanitizeEditorInfoForCode(outAttrs)
        return connection
    }
}

/**
 * Compose counterpart for code-adjacent single-line fields (find,
 * replace, symbol rename, include/exclude globs, file names):
 * no autocorrect, no capitalization, plain text class so non-ASCII
 * search strings still type. Password/secret fields elsewhere keep
 * their secure KeyboardType.Password; this is never for secrets.
 */
internal val CodeKeyboardOptions = KeyboardOptions(
    capitalization = KeyboardCapitalization.None,
    autoCorrectEnabled = false,
    keyboardType = KeyboardType.Text,
)

package com.androidharness.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Secret fields (masked with PasswordVisualTransformation) must also
 * use a password keyboard type with autocorrect off. Masking alone
 * lets the IME learn/suggest the secret and lets autofill services
 * (e.g. Samsung Pass) offer to save API keys/tokens as passwords.
 * Multiline private-key paste is the one Ascii exception, still
 * autocorrect-off (Ascii maps to the visible-password variation, so
 * the IME must not learn or suggest). Checks are per field, not per
 * file: a file-level check let a masked multiline private-key field
 * with no keyboard options hide behind a sibling password field.
 */
class SecretFieldKeyboardTest {
    @Test
    fun everyMaskedFieldUsesPasswordKeyboard() {
        val root = File("src/main/java")
        val offenders = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { "PasswordVisualTransformation" in it.readText() }
            .filter { "KeyboardType.Password" !in it.readText() }
            .map { it.path }
            .toList()
        assertTrue("masked secret fields without KeyboardType.Password: $offenders",
            offenders.isEmpty())
    }

    @Test
    fun noSecretLogging() {
        val root = File("src/main/java")
        val logLine = Regex("""Log\.[a-z]\(""")
        val secret = Regex("""(?i)\$(apiKey|token|password|secret|credential)""")
        val offenders = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                file.readLines().mapIndexedNotNull { i, line ->
                    if (logLine.containsMatchIn(line) && secret.containsMatchIn(line))
                        "${file.path}:${i + 1}" else null
                }
            }.toList()
        assertTrue("secret values in log lines: $offenders", offenders.isEmpty())
    }

    /** Balanced-paren call chunks starting at each [marker] occurrence. */
    private fun callChunks(text: String, marker: String): List<String> {
        val chunks = mutableListOf<String>()
        var from = 0
        while (true) {
            val start = text.indexOf(marker, from)
            if (start < 0) break
            var depth = 0
            var i = start + marker.length - 1
            var inString = false
            var escaped = false
            while (i < text.length) {
                val c = text[i]
                when {
                    escaped -> escaped = false
                    inString && c == '\\' -> escaped = true
                    c == '"' -> inString = !inString
                    !inString && c == '(' -> depth++
                    !inString && c == ')' -> {
                        depth--
                        if (depth == 0) break
                    }
                }
                i++
            }
            chunks += text.substring(start, minOf(i + 1, text.length))
            from = i + 1
        }
        return chunks
    }

    private fun mainSources(): List<Pair<String, String>> =
        File("src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.path to it.readText() }
            .toList()

    @Test
    fun everyMaskedFieldItselfUsesNoLearnKeyboard() {
        val offenders = mutableListOf<String>()
        for ((path, text) in mainSources()) {
            for (marker in listOf("OutlinedTextField(", "BasicTextField(", "VoiceField(")) {
                for (chunk in callChunks(text, marker)) {
                    if ("PasswordVisualTransformation" !in chunk) continue
                    val noLearn = "KeyboardType.Password" in chunk || "KeyboardType.Ascii" in chunk
                    val noCorrect = "autoCorrectEnabled = false" in chunk ||
                        "autoCorrectEnabled = !" in chunk
                    if (!noLearn || !noCorrect) offenders += "$path: ${chunk.lineSequence().first()}"
                }
            }
        }
        assertTrue("masked fields without no-learn keyboard + autocorrect off: $offenders",
            offenders.isEmpty())
    }

    @Test
    fun everyPasswordKeyboardDisablesAutocorrect() {
        val offenders = mutableListOf<String>()
        for ((path, text) in mainSources()) {
            for (chunk in callChunks(text, "KeyboardOptions(")) {
                if ("KeyboardType.Password" !in chunk) continue
                if ("autoCorrectEnabled = false" !in chunk && "autoCorrectEnabled = !" !in chunk)
                    offenders += "$path: ${chunk.lineSequence().first()}"
            }
        }
        assertTrue("password keyboards with autocorrect left on: $offenders",
            offenders.isEmpty())
    }

    @Test
    fun unmaskedSecretBearingFieldsUseNoLearnKeyboard() {
        // Fields that routinely hold secrets without masking: MCP env
        // vars / Authorization headers / command+args, the raw config
        // document, pasted plugin/MCP install commands, and the
        // terminal command line. Each must use the Ascii
        // (visible-password) keyboard with autocorrect off.
        val pins = mapOf(
            "src/main/java/com/androidharness/app/ui/settings/SettingsScreen.kt" to 4,
            "src/main/java/com/androidharness/app/ui/settings/ConfigurationSection.kt" to 1,
            "src/main/java/com/androidharness/app/ui/settings/PluginManagerSection.kt" to 1,
            "src/main/java/com/androidharness/app/ui/terminal/TerminalScreen.kt" to 1,
        )
        for ((path, minAscii) in pins) {
            val text = File(path).readText()
            val ascii = text.split("KeyboardType.Ascii").size - 1
            assertTrue("$path: expected >= $minAscii Ascii no-learn fields, found $ascii",
                ascii >= minAscii)
        }
        val terminal = File(
            "src/main/java/com/androidharness/app/ui/terminal/TerminalCanvasView.kt").readText()
        assertTrue("terminal input must opt out of personalized learning",
            "IME_FLAG_NO_PERSONALIZED_LEARNING" in terminal)
    }
}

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
 * autocorrect-off.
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
}

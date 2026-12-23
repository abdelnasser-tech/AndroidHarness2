package com.androidharness.app.llm

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyInstallIdTest {

    @After fun restoreFallback() = PromptCachePolicy.clearSafetySecretForTest()

    @Test fun `identifier is stable per install secret and differs across installs`() {
        val first = PromptCachePolicy.newSafetyInstallSecret()
        val second = PromptCachePolicy.newSafetyInstallSecret()
        assertTrue(PromptCachePolicy.isValidSafetyInstallSecret(first))
        assertTrue(PromptCachePolicy.isValidSafetyInstallSecret(second))
        assertFalse(first == second)

        val id = PromptCachePolicy.safetyIdentifierFor(first)
        // Same secret, same identifier, every time: restarts and sessions
        // of one install must not rotate it.
        assertEquals(id, PromptCachePolicy.safetyIdentifierFor(first))
        assertFalse(id == PromptCachePolicy.safetyIdentifierFor(second))
        // Bounded for Meta's 64-char limit, and the raw secret never appears.
        assertTrue(id.length <= 64)
        assertEquals(32, id.length)
        assertFalse(id.contains(first.take(16)))
        assertTrue(id.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test fun `install plumbing replaces the constant and blank never clobbers`() {
        PromptCachePolicy.clearSafetySecretForTest()
        val fallback = PromptCachePolicy.safetyIdentifier
        val secret = PromptCachePolicy.newSafetyInstallSecret()
        PromptCachePolicy.installSafetySecret(secret)
        assertEquals(PromptCachePolicy.safetyIdentifierFor(secret), PromptCachePolicy.safetyIdentifier)
        assertFalse(PromptCachePolicy.safetyIdentifier == fallback)
        // A failed/blank read at startup keeps the installed value.
        PromptCachePolicy.installSafetySecret(null)
        PromptCachePolicy.installSafetySecret("  ")
        assertEquals(PromptCachePolicy.safetyIdentifierFor(secret), PromptCachePolicy.safetyIdentifier)
        // Reinstalling the same persisted secret is a no-op value-wise.
        PromptCachePolicy.installSafetySecret(secret)
        assertEquals(PromptCachePolicy.safetyIdentifierFor(secret), PromptCachePolicy.safetyIdentifier)
    }

    @Test fun `keystore failure fallback is per-process random, never a constant or empty hash`() {
        PromptCachePolicy.clearSafetySecretForTest()
        // installSafetySecret never ran (keystore threw at startup, the
        // runCatching in AppContainer swallowed it): the identifier sent
        // must not be derivable from a constant every install shares.
        val fallback = PromptCachePolicy.safetyIdentifier
        assertEquals(32, fallback.length)
        assertFalse(fallback == PromptCachePolicy.safetyIdentifierFor(""))
        assertFalse(fallback == PromptCachePolicy.safetyIdentifierFor("androidharness2"))
        assertFalse(fallback == PromptCachePolicy.safetyIdentifierFor("fallback"))
        // Stable within the process so sticky routing does not churn.
        assertEquals(fallback, PromptCachePolicy.safetyIdentifier)
        // A blank late install does not replace it with an empty hash.
        PromptCachePolicy.installSafetySecret(null)
        PromptCachePolicy.installSafetySecret("")
        assertEquals(fallback, PromptCachePolicy.safetyIdentifier)
    }

    @Test fun `secret validation rejects malformed stored values`() {
        assertFalse(PromptCachePolicy.isValidSafetyInstallSecret(null))
        assertFalse(PromptCachePolicy.isValidSafetyInstallSecret(""))
        assertFalse(PromptCachePolicy.isValidSafetyInstallSecret("a".repeat(63)))
        assertFalse(PromptCachePolicy.isValidSafetyInstallSecret("A".repeat(64)))
        assertFalse(PromptCachePolicy.isValidSafetyInstallSecret("g".repeat(64)))
        assertTrue(PromptCachePolicy.isValidSafetyInstallSecret("0123456789abcdef".repeat(4)))
    }

    @Test fun `meta key model hash separates truncation and punctuation collisions`() {
        val prefix = PromptCachePolicy.prefixHash("system")
        // Differ only past the readable fragment.
        val longA = PromptCachePolicy.metaKey("muse-ember-1.1-variant-alpha", "chat", "main", prefix)
        val longB = PromptCachePolicy.metaKey("muse-ember-1.1-variant-beta", "chat", "main", prefix)
        assertFalse(longA == longB)
        // Differ only in punctuation that sanitization maps to "-".
        val punctA = PromptCachePolicy.metaKey("meta/muse spark", "chat", "main", prefix)
        val punctB = PromptCachePolicy.metaKey("meta-muse-spark", "chat", "main", prefix)
        assertFalse(punctA == punctB)
        // Same model stays identical, and the worst-case shape stays bounded
        // with the full prefix hash intact.
        assertEquals(longA, PromptCachePolicy.metaKey("muse-ember-1.1-variant-alpha", "chat", "main", prefix))
        val worst = PromptCachePolicy.metaKey("m".repeat(200), "responses", "compaction", prefix)
        assertTrue(worst, worst.length <= 64)
        assertTrue(worst, worst.endsWith(prefix.take(12)))
        assertTrue(worst, worst.contains(":responses:compaction:"))
    }
}

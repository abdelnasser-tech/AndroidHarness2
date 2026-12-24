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
        val prefix = PromptCachePolicy.routingHeadHash("system")
        // Differ only past the readable fragment.
        val longA = PromptCachePolicy.metaKey("muse-ember-1.1-variant-alpha", "chat", "main", prefix)
        val longB = PromptCachePolicy.metaKey("muse-ember-1.1-variant-beta", "chat", "main", prefix)
        assertFalse(longA == longB)
        // Differ only in punctuation that sanitization maps to "-".
        val punctA = PromptCachePolicy.metaKey("meta/muse spark", "chat", "main", prefix)
        val punctB = PromptCachePolicy.metaKey("meta-muse-spark", "chat", "main", prefix)
        assertFalse(punctA == punctB)
        // Same model stays identical, and the worst-case shape stays bounded
        // with the routing hash intact.
        assertEquals(longA, PromptCachePolicy.metaKey("muse-ember-1.1-variant-alpha", "chat", "main", prefix))
        val worst = PromptCachePolicy.metaKey("m".repeat(200), "responses", "compaction", prefix)
        assertTrue(worst, worst.length <= 64)
        assertTrue(worst, worst.endsWith(prefix.take(12)))
        assertTrue(worst, worst.contains(":responses:compaction:"))
    }

    @Test fun `meta key survives system tail rebuild but not head change`() {
        val head = "You are AndroidHarness. " + "core rules ".repeat(400)
        assertTrue(head.length > PromptCachePolicy.ROUTING_HEAD_CHARS)
        val before = PromptCachePolicy.metaKey(
            "muse-ember-1.1", "responses", "main",
            PromptCachePolicy.routingHeadHash(head + "# Skills\ncatalog v1\n# Memory\nold"))
        // Catalog/memory/repo-map tail rebuild: same routing key, so the
        // request lands on the backend holding the unchanged head.
        val rebuilt = PromptCachePolicy.metaKey(
            "muse-ember-1.1", "responses", "main",
            PromptCachePolicy.routingHeadHash(head + "# Skills\ncatalog v2\n# Memory\nnew\n# Repo map\nx"))
        assertEquals(before, rebuilt)
        // Head change (workspace/chat identity) diverges near token 0 and
        // must re-route.
        val otherHead = PromptCachePolicy.metaKey(
            "muse-ember-1.1", "responses", "main",
            PromptCachePolicy.routingHeadHash("You are a different agent. " + head))
        assertFalse(before == otherHead)
        // Wire and class still partition: chat vs responses serialize
        // different prefixes, cold compaction is not main.
        assertFalse(before == PromptCachePolicy.metaKey(
            "muse-ember-1.1", "chat", "main",
            PromptCachePolicy.routingHeadHash(head)))
        assertFalse(before == PromptCachePolicy.metaKey(
            "muse-ember-1.1", "responses", "compaction",
            PromptCachePolicy.routingHeadHash(head)))
        // Warm aside/compaction/keepalive pin routing class to main, so
        // their key equals the main key for the same head exactly.
        assertEquals(before, PromptCachePolicy.metaKey(
            "muse-ember-1.1", "responses",
            PromptCachePolicy.routingClass(
                RequestOptions(cacheClass = "aside", cacheRoutingClass = "main")),
            PromptCachePolicy.routingHeadHash(head + "tail")))
        // Derived sticky identity (OpenAI/OpenRouter, no session id) is
        // likewise tail-stable.
        assertEquals(
            PromptCachePolicy.derivedSessionIdentity(head + "tail v1", "gpt-5.5", "main"),
            PromptCachePolicy.derivedSessionIdentity(head + "tail v2", "gpt-5.5", "main"))
    }

    @Test fun `safety hash covers sent identifier and header order is hashed`() {
        val meta = ProviderConfig(
            "meta", "Meta", ProviderType.OPENAI_RESPONSES,
            "https://api.meta.ai/v1", "muse-ember-1.1")
        val options = RequestOptions(cacheClass = "main")
        PromptCachePolicy.installSafetySecret("a".repeat(64))
        val first = PromptCachePolicy.safetyHash(meta, options)
        assertEquals(first, PromptCachePolicy.safetyHash(meta, options))
        // A reminted install secret (migration/keystore reset) moves it.
        PromptCachePolicy.installSafetySecret("b".repeat(64))
        assertFalse(first == PromptCachePolicy.safetyHash(meta, options))
        // Strip 2 sends no safety identifier: absent sentinel, stable
        // across secrets.
        val stripped = options.copy(cacheStrip = 2)
        val absent = PromptCachePolicy.safetyHash(meta, stripped)
        PromptCachePolicy.installSafetySecret("a".repeat(64))
        assertEquals(absent, PromptCachePolicy.safetyHash(meta, stripped))
        assertFalse(absent == first)
        // Non-Meta gateway sends none either.
        val gateway = meta.copy(baseUrl = "https://gateway.example/v1")
        assertEquals(absent, PromptCachePolicy.safetyHash(gateway, options))

        // Same headers, different order: headersHash sorts (same),
        // headersOrderHash keeps wire order (changed).
        val h1 = ProviderHeader("X-One", "1")
        val h2 = ProviderHeader("X-Two", "2")
        val ordered = meta.copy(headers = listOf(h1, h2))
        val reordered = meta.copy(headers = listOf(h2, h1))
        assertEquals(
            PromptCachePolicy.headersHash(ordered),
            PromptCachePolicy.headersHash(reordered))
        assertFalse(
            PromptCachePolicy.headersOrderHash(ordered) ==
                PromptCachePolicy.headersOrderHash(reordered))
    }
}

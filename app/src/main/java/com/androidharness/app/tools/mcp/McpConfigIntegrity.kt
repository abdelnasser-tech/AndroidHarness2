package com.androidharness.app.tools.mcp

import java.security.MessageDigest

/**
 * Integrity decision for an existing mcp-servers.json.
 *
 * The .hmac sidecar has been written alongside every save since this
 * fork's first commit, so there is no pre-HMAC era to migrate from: an
 * existing config whose sidecar is missing was tampered with (edit the
 * JSON, delete the sidecar, and the old code re-signed whatever it found).
 * Bootstrap signing happens only when persist() creates a brand-new
 * config; loadServers never adopts an unsigned existing file.
 */
internal object McpConfigIntegrity {

    enum class Decision { VERIFIED, TAMPERED, DEGRADED }

    /**
     * @param stored sidecar contents, null when the sidecar is missing.
     * @param expected freshly computed HMAC, null when AndroidKeyStore is
     *   unavailable (verification degraded: accept, but surface it).
     */
    fun decide(stored: String?, expected: String?): Decision = when {
        expected == null -> Decision.DEGRADED
        stored == null -> Decision.TAMPERED
        MessageDigest.isEqual(
            stored.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8),
        ) -> Decision.VERIFIED
        else -> Decision.TAMPERED
    }
}

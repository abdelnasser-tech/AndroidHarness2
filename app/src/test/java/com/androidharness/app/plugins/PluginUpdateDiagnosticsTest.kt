package com.androidharness.app.plugins

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

class PluginUpdateDiagnosticsTest {
    @Test fun timeoutSummaryNamesPhaseHostProgressAndPreservedVersion() {
        val tracker = PluginUpdateTracker(
            plugin = "academy-guide", installedVersion = "0.0.0",
            sourceKind = "github", sourceHost = "github.com",
            timeoutMs = 600_000, startedAt = 1_000,
        )
        tracker.network("dnsStart", "github.com", 2_000)
        tracker.progress("downloading", 123, 456, now = 3_000)
        val diagnostic = tracker.fail(null, "Update timed out after 10 minutes", timedOut = true, now = 603_000)
        val summary = diagnostic.summary(603_000)
        assertTrue(summary, summary.contains("failed during downloading from github.com"))
        assertTrue(summary, summary.contains("123/456 bytes"))
        assertTrue(summary, summary.contains("timeout 10m"))
        assertTrue(summary, summary.contains("Installed version 0.0.0 preserved"))
        val copy = diagnostic.copyText(603_000)
        assertTrue(copy.contains("Timeline +"))
        assertFalse(copy.contains("https://"))
    }

    @Test fun networkClassificationDistinguishesGuardDnsTcpTlsAndSiteDown() {
        assertEquals(UpdateNetworkKind.INTENTIONAL_BLOCK,
            classifyUpdateNetwork(null, "domain blocked by guard"))
        assertEquals(UpdateNetworkKind.DNS_FAILURE,
            classifyUpdateNetwork(UnknownHostException("github.com"), null))
        assertEquals(UpdateNetworkKind.TCP_DROP,
            classifyUpdateNetwork(ConnectException("connection reset"), null))
        assertEquals(UpdateNetworkKind.TLS_FAILURE,
            classifyUpdateNetwork(SSLException("handshake failed"), null))
        assertEquals(UpdateNetworkKind.SITE_DOWN_POSSIBLE,
            classifyUpdateNetwork(null, "source returned HTTP 503"))
        assertEquals(UpdateNetworkKind.HTTP_ERROR,
            classifyUpdateNetwork(null, "source returned HTTP 404"))
    }

    @Test fun runtimeProblemDoesNotClaimPreviousVersionPreserved() {
        val tracker = PluginUpdateTracker("p", "1.0", "npm", "registry.npmjs.org", 600_000, 1_000)
        val diagnostic = tracker.runtimeProblem("runtime failed", 2_000)
        assertFalse(diagnostic.installedPreserved)
        assertTrue(diagnostic.summary(2_000).contains("not preserved"))
    }
}

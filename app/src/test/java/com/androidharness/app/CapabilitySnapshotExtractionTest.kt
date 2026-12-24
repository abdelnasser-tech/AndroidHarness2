package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for god-object slice 2: the live capability self-model
 * for env_status lives in CapabilitySnapshotBuilder, AppContainer only
 * delegates, and the behavior-bearing literals (MCP states, backup and
 * keepalive wording) moved verbatim — no env_status output change may
 * ride along with the extraction.
 */
class CapabilitySnapshotExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAndKeepsCallSite() {
        val app = source("HarnessApp.kt")
        assertTrue(app.contains(") = capabilitySnapshots.snapshot(sessionId, workspace)"))
        assertTrue(source("ToolRegistryWiring.kt").contains(
            "capabilityReport = { sessionId, workspace -> capabilitySnapshot(sessionId, workspace).render() }"))
        // Delegate definition only; the registry call site moved to
        // ToolRegistryWiring.kt (pinned there).
        // Registry call site moved with ToolRegistry construction.
        assertTrue(source("ToolRegistryWiring.kt").contains(
            "capabilityReport = { sessionId, workspace -> capabilitySnapshot(sessionId, workspace).render() }"))
        // Delegate definition only in the container.
        assertEquals(1, Regex("capabilitySnapshot\\(").findAll(app).count())
        assertFalse(app.contains("not connected yet"))
        assertFalse(app.contains("problem-cache diagnostics name pending"))
        assertFalse(app.contains("Backup now shows queued"))
    }

    @Test
    fun movedLiteralsAreVerbatim() {
        val moved = source("CapabilitySnapshotBuilder.kt")
        for (literal in listOf(
            "\"disabled\"", "\"not connected yet\"",
            "\" / \"", "\"unknown\"",
            "Backup now shows queued and running phase in Settings, Backup, Daily automatic backups",
            "problem-cache diagnostics name pending tool-schema fold changes",
            "Meta 24h retention=",
            "managedComponents().lines(app, pluginRecords)",
            "environmentForAgent(null, sessionId)",
            "chatSection = chatSection",
        )) {
            assertTrue(literal, moved.contains(literal))
        }
    }
}

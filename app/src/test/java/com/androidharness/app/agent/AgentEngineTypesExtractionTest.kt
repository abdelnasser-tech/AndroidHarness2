package com.androidharness.app.agent

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the AgentEngine remaining-cluster audit slice: the
 * top-level declarations that preceded the engine class (permission and
 * agent modes, cache-diagnostics helpers, approval/question/environment
 * requests, missing-toolchain detection, ContextEstimate, AgentEvent)
 * moved verbatim into AgentEngineTypes.kt, same package, so every call
 * site is unchanged. No label, event, or diagnostics wording may ride
 * along with the extraction. performWithPermission and its seam were
 * deliberately not touched (in flight elsewhere).
 */
class AgentEngineTypesExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/agent/$name").readText()

    @Test
    fun declarationsLiveInTypesFileNotEngine() {
        val engine = source("AgentEngine.kt")
        val types = source("AgentEngineTypes.kt")
        for (decl in listOf(
            "enum class PermissionMode",
            "internal fun cacheDiagnosticsFor(",
            "internal fun compactionCacheLabel(",
            "enum class AgentMode",
            "class ApprovalRequest(",
            "class QuestionRequest(",
            "class EnvironmentRequest(",
            "internal fun detectMissingHeadlineTool(",
            "internal fun missingAndroidToolchain(",
            "data class ContextEstimate(",
            "sealed interface AgentEvent",
        )) {
            assertTrue(decl, types.contains(decl))
            assertFalse(decl, engine.contains(decl))
        }
        assertTrue(engine.contains("class AgentEngine("))
        // Permission execution later extracted to ToolExecutionGuard;
        // the engine only delegates through the PerformHost seam.
        assertTrue(engine.contains("ToolExecutionGuard.performWithPermission("))
        assertFalse(engine.contains("private suspend fun performWithPermission("))
    }

    @Test
    fun movedLiteralsAreVerbatim() {
        val types = source("AgentEngineTypes.kt")
        for (literal in listOf(
            "\"Confirm everything\"", "\"Confirm risky actions\"",
            "\"Full auto\"", "\"Full access\"",
            "\"compactionWarm\"", "\"compactionColdDifferentModel\"",
            "\"compactionColdNoPrefix\"",
            "data class Finished(val reason: String? = null) : AgentEvent",
        )) {
            assertTrue(literal, types.contains(literal))
        }
    }

    @Test
    fun behaviorPinsUnchanged() {
        assertEquals("Full access", PermissionMode.FULL_ACCESS.label)
        assertEquals(4, PermissionMode.entries.size)
        assertEquals(2, AgentMode.entries.size)
        assertEquals(1_456, ContextEstimate(1_000, 100, 100).total)
        assertFalse(InstallApproval.required(PermissionMode.FULL_ACCESS))
        assertTrue(InstallApproval.required(PermissionMode.CONFIRM_RISKY))
    }
}

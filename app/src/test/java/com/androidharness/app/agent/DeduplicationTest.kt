package com.androidharness.app.agent

import com.androidharness.app.llm.StreamEvent
import com.androidharness.app.llm.flattened
import com.androidharness.app.tools.ToolResult
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the duplicate-code audit over the parallel extraction slices: each
 * helper that existed in two copies now has one canonical definition, and
 * the copies must not regrow. Behavior of the canonical copies is pinned
 * here and by their existing tests (EstimateHelpersTest for option
 * extraction, SecretRedactorTest for redaction).
 */
class DeduplicationTest {

    private fun agentSources(): Map<String, String> =
        File("src/main/java/com/androidharness/app/agent")
            .listFiles { file -> file.extension == "kt" }
            .orEmpty()
            .associate { it.name to it.readText() }

    private fun definitionSites(sources: Map<String, String>, needle: String): List<String> =
        sources.entries
            .flatMap { (name, text) -> List(text.split(needle).size - 1) { name } }
            .sorted()

    @Test
    fun eachDedupedHelperHasOneDefinition() {
        val sources = agentSources()
        assertTrue(sources.isNotEmpty())
        assertEquals(
            listOf("EstimateHelpers.kt"),
            definitionSites(sources, "fun extractOptionsFromQuestion("),
        )
        assertEquals(
            listOf("EstimateHelpers.kt"),
            definitionSites(sources, "val OPTION_BULLET"),
        )
        assertEquals(
            listOf("ToolExecutionGuard.kt"),
            definitionSites(sources, "fun ToolResult.redacted()"),
        )
        assertEquals(
            listOf("ToolCallDedupe.kt"),
            definitionSites(sources, "fun mutatingFlag("),
        )
        val llm = File("src/main/java/com/androidharness/app/llm/Llm.kt").readText()
        assertEquals(1, llm.split("fun StreamEvent.flattened()").size - 1)
        assertEquals(emptyList<String>(), definitionSites(sources, "fun StreamEvent.flattened()"))
        assertEquals(
            listOf("FrozenSystemCache.kt"),
            definitionSites(sources, "fun trimToSessionCap("),
        )
        // The pre-dedupe names must not come back.
        for ((name, text) in sources) {
            assertFalse(name, text.contains("fun trimPins("))
            assertFalse(name, text.contains("fun trimMemory("))
            assertFalse(name, text.contains("fun flatten("))
        }
    }

    @Test
    fun canonicalCopiesKeepTheirBehavior() {
        // Redaction: secret-shaped output is scrubbed, ok flag kept.
        val redacted = ToolResult(true, "key=sk-1234567890abcdef").redacted()
        assertTrue(redacted.ok)
        assertFalse(redacted.output.contains("sk-1234567890abcdef"))

        // Mutating-flag list shared by both shell classifiers.
        assertTrue(ReadOnlyToolCallPolicy.mutatingFlag("--write"))
        assertTrue(ReadOnlyToolCallPolicy.mutatingFlag("--output=/tmp/x"))
        assertTrue(ReadOnlyToolCallPolicy.mutatingFlag("-F"))
        assertFalse(ReadOnlyToolCallPolicy.mutatingFlag("--verbose"))
        assertFalse(ReadOnlyToolCallPolicy.mutatingFlag("status"))

        // Batch flattening is recursive and order-preserving.
        val a = StreamEvent.TextDelta("a")
        val b = StreamEvent.TextDelta("b")
        val c = StreamEvent.TextDelta("c")
        val nested = StreamEvent.Batch(listOf(a, StreamEvent.Batch(listOf(b, c))))
        assertEquals(listOf(a, b, c), nested.flattened())
        assertEquals(listOf(a), a.flattened())
    }
}

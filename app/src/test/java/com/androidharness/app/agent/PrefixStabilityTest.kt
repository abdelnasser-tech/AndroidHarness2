package com.androidharness.app.agent

import com.androidharness.app.data.AppSettings
import com.androidharness.app.llm.ToolSchema
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefixStabilityTest {

    @Test
    fun `mid-run settings writes do not move prefix fields but live fields pass`() {
        val snapshot = PrefixSettings.from(AppSettings())
        val live = AppSettings().copy(
            subagentsEnabled = false,
            storageAccessCards = false,
            deferTools = false,
            componentsOnDemand = false,
            autoContinueQuestions = false,
            streamStallTimeoutSeconds = 42,
            learnedContextLimits = mapOf("m" to 1234),
        )
        val applied = snapshot.applyTo(live)
        assertTrue(applied.subagentsEnabled)
        assertTrue(applied.storageAccessCards)
        assertTrue(applied.deferTools)
        assertTrue(applied.componentsOnDemand)
        assertTrue(applied.autoContinueQuestions)
        // Non-prefix fields stay live.
        assertEquals(42, applied.streamStallTimeoutSeconds)
        assertEquals(mapOf("m" to 1234), applied.learnedContextLimits)
    }

    @Test
    fun `settings hash covers byte determining fields only`() {
        val base = PrefixSettings.from(AppSettings())
        // Execution-gated switches ride committed context, not the key.
        val storageOff = PrefixSettings.from(AppSettings().copy(storageAccessCards = false))
        assertEquals(base.hashInput(), storageOff.hashInput())
        val subagentsOff = PrefixSettings.from(AppSettings().copy(subagentsEnabled = false))
        assertEquals(base.hashInput(), subagentsOff.hashInput())
        val deferOff = PrefixSettings.from(AppSettings().copy(deferTools = false))
        assertFalse(base.hashInput() == deferOff.hashInput())
        val unrelated = PrefixSettings.from(AppSettings().copy(streamStallTimeoutSeconds = 7))
        assertEquals(base.hashInput(), unrelated.hashInput())
    }

    private fun schema(name: String, description: String = name) =
        ToolSchema(name, description, buildJsonObject { })

    @Test
    fun `tool presence first sighting wins for the run`() {
        val snapshot = ToolPresenceSnapshot()
        val first = snapshot.stabilize("ACT|true", listOf(schema("b"), schema("a")))
        assertEquals(listOf("a", "b"), first.map { it.name })
        // Late-appearing tool, disappearing tool, and description change
        // all leave the run's schema list byte-identical.
        val later = snapshot.stabilize("ACT|true", listOf(schema("a", "changed"), schema("c")))
        assertEquals(first, later)
    }

    @Test
    fun `tool presence keys separate deliberate mode switches`() {
        val snapshot = ToolPresenceSnapshot()
        snapshot.stabilize("ACT|true", listOf(schema("a"), schema("write")))
        val plan = snapshot.stabilize("PLAN|true", listOf(schema("a")))
        assertEquals(listOf("a"), plan.map { it.name })
    }

    @Test
    fun `hook tail start notes once, one-shots exactly once`() {
        val round1 = HookTailText.build("\n\nstart", "drain1", "prompt1", firstRound = true)
        assertTrue(round1.contains("start"))
        assertTrue(round1.contains("drain1"))
        assertTrue(round1.contains("prompt1"))
        val round2 = HookTailText.build("\n\nstart", "", "", firstRound = false)
        assertEquals("", round2)
        val round3 = HookTailText.build("\n\nstart", "drain2", "", firstRound = false)
        assertFalse(round3.contains("start"))
        assertTrue(round3.contains("drain2"))
    }
}

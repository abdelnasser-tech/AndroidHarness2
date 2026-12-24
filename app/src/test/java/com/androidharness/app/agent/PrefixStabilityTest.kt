package com.androidharness.app.agent

import com.androidharness.app.caveman.CavemanIntensity
import com.androidharness.app.data.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
        assertEquals(base.hashInput(), deferOff.hashInput())
        val cavemanInstalled = PrefixSettings.from(AppSettings().copy(cavemanInstalled = true))
        assertEquals(base.hashInput(), cavemanInstalled.hashInput())
        val unrelated = PrefixSettings.from(AppSettings().copy(streamStallTimeoutSeconds = 7))
        assertEquals(base.hashInput(), unrelated.hashInput())
    }

    @Test
    fun `hash input canonicalizes byte-neutral caveman and components states`() {
        fun hash(
            settings: AppSettings,
            isChat: Boolean = false,
            swap: Boolean = true,
        ) = PrefixSettings.from(settings).hashInput(isChat, swap)
        val base = AppSettings()
        // Wenyan at OFF: no caveman block exists to carry the rule.
        assertEquals(
            hash(base),
            hash(base.copy(cavemanWenyan = true)),
        )
        // Caveman is Code-only; Chat hashes ignore intensity/wenyan.
        val caveman = base.copy(
            cavemanIntensity = CavemanIntensity.FULL, cavemanWenyan = true)
        assertEquals(hash(base, isChat = true), hash(caveman, isChat = true))
        // Intensity/wenyan are byte-neutral while caveman is not
        // installed (apply is a no-op), so flipping them in
        // Settings before installing must not rebuild Code either.
        assertEquals(hash(base), hash(caveman))
        // Once installed, Code rebuilds for a real style change,
        // and wenyan matters once intensity is on. The install
        // transition itself defers in FrozenSystemCache, not here.
        val installed = caveman.copy(cavemanInstalled = true)
        assertNotEquals(hash(base), hash(installed))
        assertNotEquals(
            hash(installed.copy(cavemanWenyan = false)),
            hash(installed),
        )
        assertEquals(
            hash(base.copy(cavemanInstalled = true)),
            hash(base),
        )
        // Components toggle is byte-neutral without visual_guide,
        // and byte-determining with it.
        val componentsOff = base.copy(componentsOnDemand = false)
        assertEquals(hash(base, swap = false), hash(componentsOff, swap = false))
        assertNotEquals(hash(base), hash(componentsOff))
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
        // No leading blank line when start notes are absent or not
        // first-round; present parts join with exactly one separator.
        assertEquals("drain2", round3)
        assertEquals("drain", HookTailText.build("", "drain", "", firstRound = true))
        assertEquals("prompt", HookTailText.build("", "", "prompt", firstRound = false))
        assertEquals(
            "start\n\ndrain1\n\nprompt1",
            HookTailText.build("\n\nstart", "drain1", "prompt1", firstRound = true))
        assertEquals("", HookTailText.build("", "", "", firstRound = true))
    }
}

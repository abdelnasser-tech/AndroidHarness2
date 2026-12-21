package com.androidharness.app.repomap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RepoMapTierTest {

    private fun entries(count: Int, signatureChars: Int): List<FileEntry> =
        (1..count).map { i ->
            FileEntry(
                "src/File$i.kt",
                listOf(SymbolInfo("File$i", "class", "class File$i " + "x".repeat(signatureChars), 1)),
            )
        }

    @Test
    fun `tier hysteresis keeps previous tier through small overflow`() {
        val small = entries(10, 20)
        val (text1, tier1) = RepoMapGenerator.generateTiered(small, maxChars = 1_000)
        assertEquals(1, tier1)
        assertTrue(text1.length <= 1_000)
        // Grow just past the cap: without hysteresis this flips to a
        // poorer tier and rewrites the whole outline format.
        // Tier 1 outline lands just over 1,000 chars, inside the 10
        // percent hysteresis margin (1,100).
        val grown = entries(10, 72)
        val (_, tierNoHistory) = RepoMapGenerator.generateTiered(grown, maxChars = 1_000)
        val (keptText, tierKept) = RepoMapGenerator.generateTiered(grown, maxChars = 1_000, previousTier = 1)
        assertTrue(tierNoHistory > 1)
        assertEquals(1, tierKept)
        assertTrue(keptText.length in 1_001..1_100)
        // Far past the margin the poorer tier wins again.
        val huge = entries(10, 400)
        val (_, tierHuge) = RepoMapGenerator.generateTiered(huge, maxChars = 1_000, previousTier = 1)
        assertTrue(tierHuge > 1)
    }

    @Test
    fun `generate stays deterministic and sorted`() {
        val shuffled = entries(5, 10).reversed()
        assertEquals(
            RepoMapGenerator.generate(entries(5, 10), 10_000),
            RepoMapGenerator.generate(shuffled, 10_000),
        )
    }
}

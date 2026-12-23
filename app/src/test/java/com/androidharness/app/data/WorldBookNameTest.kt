package com.androidharness.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Entries (and groups) must have real names: a short human label, not the
 * doctrine pasted into the title. The manager blocks a human saving a
 * doctrine title; stored/imported ones are renamed deterministically by
 * migration instead (WorldBookNameMigrationTest).
 */
class WorldBookNameTest {
    private fun entry(title: String, content: String = "Guards the gate and hoards gold.") =
        WorldBook.Entry(
            id = "e", title = title, keywords = listOf("dragon"),
            content = content, groupId = WorldBook.UNGROUPED_ID, groupPath = "Ungrouped",
        )

    private fun titleErrors(title: String, content: String = "Guards the gate and hoards gold.") =
        WorldBook.validateEntry(entry(title, content))

    @Test fun legitimateNamesPass() {
        val valid = listOf(
            "Dragon",
            "Repo-First Coding",
            "Mum's house rules",
            "Dragon 2",
            "AH2 Rules",
            "NASA Mission Rules",
            "AH2 MCP JADX Rules",
            "DRAGON",
            "Dragon (red)",
            "Star Wars: Episode IV",
            "Dr. Who",
            "Entry 1",
            "Ungrouped",
            "Core Rules",
            "Café Über Alles",
            "Дом у реки",
            "龙的巢穴",
            "naïve façade — notes",
            "O'Brien-Smith family",
            "Switch 2 homebrew",
            // Generic labels are poor generated names, but a human may
            // still save one deliberately; migration only regenerates
            // poor names it generated itself.
            "High Priority",
            "Something to Live For",
            // Exactly at both caps: 60 characters, 8 words.
            "One two three four five six seven eight".padEnd(60, 'x'),
        )
        for (name in valid) {
            assertEquals("expected valid: $name", emptyList<String>(), titleErrors(name))
        }
    }

    @Test fun doctrineTitlesFail() {
        val invalid = listOf(
            // The screenshot title, verbatim as far as it was visible.
            "REPO-FIRST CODING DOCTRINE - ALWAYS ACTIVE (2026-11-11, user order: close the di",
            "REPO-FIRST CODING DOCTRINE - ALWAYS ACTIVE",
            "Always active user order close the distance to Claude on app fork work",
            "One two three four five six seven eight nine",
            "x".repeat(61),
            "First line\nSecond line",
            "Tab\tseparated name",
            "12345",
            "!!! ???",
            "Coding rules (2026-11-11)",
            "Coding rules (user order from November)",
            "Rules 2026-11-11",
            "Rules 11/11/2026",
            // A time alone and a fragment are not names, whoever wrote
            // them (Dec 23, 2026 device evidence).
            "04:36 Cdt",
            "04:36",
            "Whenever the user's",
            "Close the distance and",
            "Rules for the",
            "",
            "   ",
        )
        for (name in invalid) {
            val errors = titleErrors(name)
            assertTrue("expected invalid: $name", errors.isNotEmpty())
            assertTrue(
                "error must show what a real name looks like: $errors",
                errors.any { it.contains("real name") && it.contains("Repo-First Coding") },
            )
        }
    }

    @Test fun screenshotEntryFailsForEveryReasonAtOnce() {
        val errors = titleErrors(
            "REPO-FIRST CODING DOCTRINE - ALWAYS ACTIVE (2026-11-11, user order: close the di",
            content = "REPO-FIRST CODING DOCTRINE - ALWAYS ACTIVE " +
                "(2026-11-11, user order: close the distance to Claude on app/fork work).\n\n" +
                "Use for every build, fork, patch.",
        )
        assertEquals(1, errors.size)
        val error = errors.single()
        assertTrue(error.contains("characters"))
        assertTrue(error.contains("all caps"))
        assertTrue(error.contains("date"))
        assertTrue(error.contains("parenthetical"))
        assertTrue(error.contains("copies the content's opening line"))
    }

    @Test fun titleMustNotCopyContentOpening() {
        // Exact header copy, with or without markdown.
        assertTrue(titleErrors("Repo-First Coding", "# Repo-First Coding\n\nDo the thing.")
            .any { it.contains("copies the content's opening line") })
        assertTrue(titleErrors("Dragon", "Dragon\n\nGuards the gate.")
            .any { it.contains("copies the content's opening line") })
        // A long title that is just the content's first words, truncated.
        assertTrue(titleErrors(
            "Close the distance to Claude on app work",
            "Close the distance to Claude on app work and keep going until parity.",
        ).any { it.contains("copies the content's opening line") })
        // But a short name that merely starts the first sentence is a name.
        assertEquals(emptyList<String>(),
            titleErrors("Dragon", "Dragon guards the gate and hoards gold."))
        assertEquals(emptyList<String>(),
            titleErrors("Repo-First Coding", "Repo-first coding means reading the repo first."))
    }

    @Test fun groupNamesFollowTheSameRule() {
        assertEquals(emptyList<String>(),
            WorldBook.validateGroup(WorldBook.Group("core", "Core Rules")))
        assertTrue(WorldBook.validateGroup(
            WorldBook.Group("core", "CORE RULES DOCTRINE - ALWAYS ACTIVE (2026-11-11, user order)"))
            .isNotEmpty())
        assertTrue(WorldBook.validateGroup(WorldBook.Group("core", "")).isNotEmpty())
    }

    @Test fun storedDoctrineTitlesParseFaithfullyAndMergeRenames() {
        val doctrine = "REPO-FIRST CODING DOCTRINE - ALWAYS ACTIVE " +
            "(2026-11-11, user order: close the distance)"
        val parsed = WorldBook.parse(
            """{"entries":[{"id":"doctrine","title":"$doctrine","keywords":["code"],
               "content":"$doctrine. Use for every build."}]}""",
        )
        // Parse stays faithful to the file and the entry still matches.
        assertEquals(doctrine, parsed.entries.single().title)
        val match = WorldBook.match(parsed, "write some code")
        assertEquals(listOf("doctrine"), match.entries.map { it.id })
        // Import/merge renames it to a generated real name instead of
        // rejecting it; the original title is preserved in extra.
        val merged = WorldBook.merge(WorldBook.Book(), parsed)
        assertEquals("Repo-First Coding", merged.entries.single().title)
        assertEquals(emptyList<String>(), WorldBook.validateEntry(merged.entries.single()))
        assertTrue(WorldBook.serialize(merged).contains(doctrine))
    }
}

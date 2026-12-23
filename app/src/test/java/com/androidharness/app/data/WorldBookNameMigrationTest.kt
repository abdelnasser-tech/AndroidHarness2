package com.androidharness.app.data

import com.androidharness.app.workspace.FileFs
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic migration of doctrine-length worldbook titles to real
 * names: stored entries rename on load (saved back once), imported and
 * agent-created entries rename on upsert/merge, and nothing else about
 * an entry changes. Original titles survive in the non-injected
 * original_title extra field.
 */
class WorldBookNameMigrationTest {
    private val screenshotTitle =
        "REPO-FIRST CODING DOCTRINE - ALWAYS ACTIVE (2026-11-11, user order: close the di"
    private val screenshotContent =
        "REPO-FIRST CODING DOCTRINE - ALWAYS ACTIVE " +
            "(2026-11-11, user order: close the distance to Claude on app/fork work).\n\n" +
            "Use for every build, fork, patch."

    private fun entry(
        id: String,
        title: String,
        content: String = "Guards the gate and hoards gold.",
        groupId: String = WorldBook.UNGROUPED_ID,
    ) = WorldBook.Entry(
        id = id, title = title, keywords = listOf("dragon"), content = content,
        groupId = groupId, groupPath = "Ungrouped",
    )

    @Test fun generatorTable() {
        val cases = listOf(
            // The screenshot title: separator cut, shouting title-cased,
            // parenthetical aside and date dropped.
            Triple(screenshotTitle, "Guards the gate.", "Repo-First Coding Doctrine"),
            // With the screenshot content the longer form would still
            // copy the content opening, so it shrinks one word further.
            Triple(screenshotTitle, screenshotContent, "Repo-First Coding"),
            Triple("CORE RULES DOCTRINE - ALWAYS ACTIVE (2026-11-11, user order)",
                null, "Core Rules Doctrine"),
            // Activation phrase stripped, then the full 8-word budget kept.
            Triple("Always active user order close the distance to Claude on app fork work",
                "x", "Close the distance to Claude on app fork"),
            Triple("One two three four five six seven eight nine",
                "x", "One two three four five six seven eight"),
            Triple("Coding rules (2026-11-11)", "x", "Coding rules"),
            Triple("Coding rules (user order from November)", "x", "Coding rules"),
            Triple("Rules 2026-11-11", "x", "Rules"),
            Triple("IMPORTANT: NEVER PUSH WITHOUT TESTS EVER AGAIN PLEASE",
                "x", "Never Push Without Tests Ever Again Please"),
            // At most two all-caps words survive, acronyms first.
            Triple("NASA MCP JADX RULES ALWAYS ACTIVE LONG DOCTRINE TITLE HERE",
                "x", "NASA MCP Jadx Rules Always Active Long Doctrine"),
            Triple("AH2 MCP JADX RULES FOR EVERY BUILD AND EVERY FORK PATCH EVER",
                "x", "AH2 MCP JADX Rules For Every Build And"),
            // A title copying the content opening shrinks below the
            // copy threshold instead of restating the first sentence.
            Triple("Close the distance to Claude on app work",
                "Close the distance to Claude on app work and keep going.",
                "Close the distance to"),
            Triple("First line\nSecond line here", "x", "First line"),
            Triple("Tab\tseparated name", "x", "Tab separated name"),
            // Missing/unusable titles fall back to the content opening,
            // then to the generic fallback.
            Triple("", "# Dragon Hoard\n\nGold.", "Dragon"),
            Triple("12345", "# Dragon Hoard\n\nGold.", "Dragon"),
            Triple("", null, "Worldbook Entry"),
            Triple("   ", "", "Worldbook Entry"),
            // Already a real name: returned exactly as authored, even a
            // one-word name that merely starts the first sentence.
            Triple("New", "new content", "New"),
            // But a title exactly restating the whole content opening
            // is a copy, not a name, however short; nothing usable
            // remains, so the generic fallback applies.
            Triple("New", "new", "Worldbook Entry"),
            Triple("Mum's house rules", "x", "Mum's house rules"),
            Triple("Dragon (red) guards", "x", "Dragon (red) guards"),
        )
        for ((raw, content, expected) in cases) {
            val generated = WorldBook.generateRealName(raw, content)
            assertEquals("generateRealName($raw)", expected, generated)
            assertEquals(
                "generated name must be valid: $generated",
                emptyList<String>(), WorldBook.nameProblems(generated, content),
            )
            // Deterministic: same input, same output.
            assertEquals(generated, WorldBook.generateRealName(raw, content))
        }
    }

    @Test fun generatorCollisionsGetNumericSuffixes() {
        assertEquals(
            "Repo-First Coding Doctrine 2",
            WorldBook.generateRealName(
                screenshotTitle, "x", taken = setOf("Repo-First Coding Doctrine")),
        )
        assertEquals(
            "Repo-First Coding Doctrine 3",
            WorldBook.generateRealName(
                screenshotTitle, "x",
                taken = setOf("repo-first coding doctrine", "Repo-First Coding Doctrine 2")),
        )
        assertEquals(
            "Worldbook Entry 3",
            WorldBook.generateRealName(
                "", null, taken = setOf("Worldbook Entry", "Worldbook Entry 2")),
        )
        assertEquals(
            "Worldbook Group",
            WorldBook.generateRealName("", null, fallback = "Worldbook Group"),
        )
    }

    @Test fun migrateNamesPreservesEverythingButBadTitles() {
        val doctrine = entry("doctrine", screenshotTitle, screenshotContent)
            .copy(always = true, priority = 90, enabled = false,
                createdAt = "2026-11-11T00:00:00Z", updatedAt = "2026-11-12T00:00:00Z",
                injectionTarget = WorldBook.InjectionTarget.SYSTEM,
                injectionPosition = WorldBook.InjectionPosition.PREPEND)
        val valid = entry("dragon", "Dragon")
        val book = WorldBook.Book(
            groups = listOf(
                WorldBook.Group("core", "CORE RULES DOCTRINE - ALWAYS ACTIVE (2026-11-11, user order)"),
                WorldBook.Group(WorldBook.UNGROUPED_ID, "Ungrouped"),
            ),
            entries = listOf(doctrine.copy(groupId = "core", groupPath = "stale"), valid),
        )
        val migrated = WorldBook.migrateNames(book)
        // Order, ids, content, keywords, flags, placement, timestamps kept.
        assertEquals(listOf("doctrine", "dragon"), migrated.entries.map { it.id })
        val renamed = migrated.entries.first()
        assertEquals("Repo-First Coding", renamed.title)
        assertEquals(doctrine.content, renamed.content)
        assertEquals(doctrine.keywords, renamed.keywords)
        assertEquals(false, renamed.enabled)
        assertEquals(true, renamed.always)
        assertEquals(90, renamed.priority)
        assertEquals(doctrine.createdAt, renamed.createdAt)
        assertEquals(doctrine.updatedAt, renamed.updatedAt)
        assertEquals(WorldBook.InjectionTarget.SYSTEM, renamed.injectionTarget)
        assertEquals(WorldBook.InjectionPosition.PREPEND, renamed.injectionPosition)
        assertEquals("core", renamed.groupId)
        // Group renamed too, and the entry's group path follows.
        assertEquals("Core Rules Doctrine", migrated.groups.first().name)
        assertEquals("Core Rules Doctrine", renamed.groupPath)
        // Valid names untouched, no original recorded for them.
        assertEquals(valid, migrated.entries.last())
        assertEquals("Ungrouped", migrated.groups.last().name)
        assertTrue(migrated.groups.last().extra.isEmpty())
        // Originals preserved in non-injected extra fields.
        assertEquals(
            screenshotTitle,
            (renamed.extra[WorldBook.ORIGINAL_TITLE_KEY] as JsonPrimitive).contentOrNull,
        )
        assertEquals(
            "CORE RULES DOCTRINE - ALWAYS ACTIVE (2026-11-11, user order)",
            (migrated.groups.first().extra[WorldBook.ORIGINAL_NAME_KEY] as JsonPrimitive)
                .contentOrNull,
        )
        // Every migrated name passes validation.
        migrated.entries.forEach {
            assertEquals(emptyList<String>(), WorldBook.validateEntry(it))
        }
        migrated.groups.forEach {
            assertEquals(emptyList<String>(), WorldBook.validateGroup(it))
        }
        // Idempotent, and the first original wins.
        assertEquals(migrated, WorldBook.migrateNames(migrated))
        // Originals and new titles survive serialize/parse.
        val reparsed = WorldBook.parse(WorldBook.serialize(migrated))
        assertEquals("Repo-First Coding", reparsed.entries.first { it.id == "doctrine" }.title)
        assertEquals(
            screenshotTitle,
            (reparsed.entries.first { it.id == "doctrine" }
                .extra[WorldBook.ORIGINAL_TITLE_KEY] as JsonPrimitive).contentOrNull,
        )
        assertEquals("Core Rules Doctrine", reparsed.groups.first { it.id == "core" }.name)
        assertTrue(
            (reparsed.groups.first { it.id == "core" }
                .extra[WorldBook.ORIGINAL_NAME_KEY] as JsonPrimitive).contentOrNull != null)
    }

    @Test fun migrateNamesCollisionsAndValidDuplicates() {
        val book = WorldBook.Book(entries = listOf(
            entry("a", "REPO-FIRST CODING DOCTRINE - ALWAYS ACTIVE", "one"),
            entry("b", "REPO-FIRST CODING DOCTRINE - ALWAYS ACTIVE", "two"),
            entry("c", "Repo-First Coding Doctrine", "three"),
            entry("d", "Dragon", "four"),
            entry("e", "Dragon", "five"),
        ))
        val migrated = WorldBook.migrateNames(book)
        // Generated names suffix around each other and the valid title;
        // pre-existing valid duplicates are the author's business.
        assertEquals(
            listOf("Repo-First Coding Doctrine 2", "Repo-First Coding Doctrine 3",
                "Repo-First Coding Doctrine", "Dragon", "Dragon"),
            migrated.entries.map { it.title },
        )
        assertEquals(migrated, WorldBook.migrateNames(migrated))
    }

    @Test fun upsertAndMergeGenerateNamesForProgrammaticEntries() {
        var book = WorldBook.upsertEntry(
            WorldBook.Book(), entry("agent", screenshotTitle, screenshotContent),
            now = "2026-12-23T00:00:00Z")
        assertEquals("Repo-First Coding", book.entries.single().title)
        assertEquals(
            screenshotTitle,
            (book.entries.single().extra[WorldBook.ORIGINAL_TITLE_KEY] as JsonPrimitive)
                .contentOrNull,
        )
        // A valid title upserts exactly as given (the editor path).
        book = WorldBook.upsertEntry(book, entry("human", "Mum's house rules"),
            now = "2026-12-23T00:00:00Z")
        assertEquals("Mum's house rules", book.entries.first { it.id == "human" }.title)
        assertTrue(book.entries.first { it.id == "human" }.extra.isEmpty())
        // Groups likewise.
        book = WorldBook.upsertGroup(
            book, WorldBook.Group("g", "CORE RULES DOCTRINE - ALWAYS ACTIVE (2026-11-11)"))
        assertEquals("Core Rules Doctrine", book.groups.first { it.id == "g" }.name)
        // Import merge renames imported entries and groups.
        val imported = WorldBook.parse(
            """{"version":2,"groups":[{"id":"imp","name":"IMPORTED DOCTRINE RULES - ALWAYS ACTIVE","entries":[
               {"id":"x","title":"$screenshotTitle","keywords":["code"],
                "content":"Use for every build."}]}]}""")
        val merged = WorldBook.merge(WorldBook.Book(), imported)
        assertEquals("Repo-First Coding Doctrine", merged.entries.single().title)
        assertEquals("Imported Doctrine Rules", merged.groups.single().name)
        assertEquals(emptyList<String>(), WorldBook.validateEntry(merged.entries.single()))
        // Mass-transfer replace migrates too.
        val (replaced, _) = MassTransfer.applyWorldBook(
            WorldBook.Book(),
            """{"entries":[{"id":"y","title":"$screenshotTitle","content":"Use it."}]}""",
            MassImportMode.REPLACE,
        )
        assertEquals("Repo-First Coding Doctrine", replaced.entries.single().title)
    }

    @Test fun loadMigratesAndSavesBackOnce() {
        val workspace = Files.createTempDirectory("wb-migrate").toFile()
        val dir = File(workspace, ".harness/skills/worldbook")
        dir.mkdirs()
        val file = File(dir, "entries.json")
        file.writeText(
            """{"entries":[{"id":"doctrine","title":"$screenshotTitle",
               "keywords":["code"],"always":true,
               "content":"Use for every build, fork, patch."}]}""")
        val loaded = WorldBook.load(FileFs(workspace)) as WorldBook.LoadResult.Loaded
        assertEquals("Repo-First Coding Doctrine", loaded.book.entries.single().title)
        // Saved back: the file now holds the migrated book, with the
        // original title preserved and a timestamped backup alongside.
        val onDisk = WorldBook.parse(file.readText())
        assertEquals("Repo-First Coding Doctrine", onDisk.entries.single().title)
        assertEquals(
            screenshotTitle,
            (onDisk.entries.single().extra[WorldBook.ORIGINAL_TITLE_KEY] as JsonPrimitive)
                .contentOrNull,
        )
        val backups = dir.listFiles().orEmpty()
            .filter { it.name.startsWith("entries.backup-") }
        assertEquals(1, backups.size)
        assertTrue(backups.single().readText().contains(screenshotTitle))
        // Second load is a no-op: same book, no new backup, file stable.
        val before = file.readText()
        val reloaded = WorldBook.load(FileFs(workspace)) as WorldBook.LoadResult.Loaded
        assertEquals(loaded.book, reloaded.book)
        assertEquals(before, file.readText())
        assertEquals(1, dir.listFiles().orEmpty()
            .count { it.name.startsWith("entries.backup-") })
    }

    @Test fun loadLeavesValidStoreUntouched() {
        val workspace = Files.createTempDirectory("wb-valid").toFile()
        val dir = File(workspace, ".harness/skills/worldbook")
        dir.mkdirs()
        val file = File(dir, "entries.json")
        val text = """{"entries":[{"id":"dragon","title":"Dragon","content":"Guards."}]}"""
        file.writeText(text)
        val loaded = WorldBook.load(FileFs(workspace)) as WorldBook.LoadResult.Loaded
        assertEquals("Dragon", loaded.book.entries.single().title)
        assertEquals(text, file.readText())
        assertTrue(dir.listFiles().orEmpty().none { it.name.contains("backup") })
    }
}

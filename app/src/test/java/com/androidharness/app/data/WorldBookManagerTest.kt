package com.androidharness.app.data

import com.androidharness.app.workspace.FileFs
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorldBookManagerTest {
    private fun tempDir(): File = Files.createTempDirectory("wb").toFile()

    private fun writeEntries(root: File, path: String, text: String): File {
        val file = File(root, path)
        file.parentFile.mkdirs()
        file.writeText(text)
        return file
    }

    @Test fun crudRoundTripsThroughSerialize() {
        var book = WorldBook.Book()
        book = WorldBook.upsertGroup(book, WorldBook.Group("core", "Core Rules"))
        book = WorldBook.upsertEntry(book, WorldBook.Entry(
            id = "dragon", title = "Dragon", keywords = listOf("dragon"), always = false,
            content = "Guards the gate.", groupId = "core", groupPath = "",
            characterCardIds = setOf("alice"), related = setOf("castle")),
            now = "2026-12-19T00:00:00Z")
        val parsed = WorldBook.parse(WorldBook.serialize(book))
        val entry = parsed.entries.single()
        assertEquals("Core Rules", entry.groupPath)
        assertEquals(setOf("alice"), entry.characterCardIds)
        assertEquals("2026-12-19T00:00:00Z", entry.createdAt)
        // Update preserves created, bumps updated.
        val updated = WorldBook.upsertEntry(parsed, entry.copy(title = "Dragon 2"),
            now = "2026-12-20T00:00:00Z").entries.single()
        assertEquals("2026-12-19T00:00:00Z", updated.createdAt)
        assertEquals("2026-12-20T00:00:00Z", updated.updatedAt)
        // Delete group moves entries to Ungrouped; delete entry cleans related.
        val ungrouped = WorldBook.deleteGroup(book, "core")
        assertEquals(WorldBook.UNGROUPED_ID, ungrouped.entries.single().groupId)
        assertTrue(WorldBook.deleteEntry(book, "dragon").entries.isEmpty())
    }

    @Test fun mergeImportWinsByIdAndKeepsCurrent() {
        // Contents are sentences, not copies of the titles: a title that
        // exactly restates the content opening ("New" / "new") is not a
        // real name and merge would generate one instead (see
        // WorldBookNameTest.titleMustNotCopyContentOpening). Valid short
        // titles must survive merge exactly as authored.
        val current = WorldBook.parse("""{"version":2,"groups":[{"id":"a","name":"A","entries":[
            {"id":"x","title":"Old","content":"old content"},{"id":"y","title":"Keep","content":"keep content"}]}]}""")
        val imported = WorldBook.parse("""{"entries":[{"id":"x","title":"New","content":"new content"}]}""")
        val merged = WorldBook.merge(current, imported)
        assertEquals("New", merged.entries.first { it.id == "x" }.title)
        assertEquals("Keep", merged.entries.first { it.id == "y" }.title)
    }

    @Test fun fallbackResolutionAppWorkspaceThenGlobalSkills() {
        val workspace = tempDir(); val appRoot = tempDir(); val skills = tempDir()
        val fallbacks = WorldBook.fallbacks(appRoot, skills)
        assertTrue(WorldBook.load(FileFs(workspace), fallbacks) is WorldBook.LoadResult.Missing)
        File(skills, "worldbook").mkdirs()
        File(skills, "worldbook/entries.json").writeText(
            """{"entries":[{"id":"g","title":"Global","content":"g"}]}""")
        var loaded = WorldBook.load(FileFs(workspace), fallbacks) as WorldBook.LoadResult.Loaded
        assertEquals(WorldBook.Source.GLOBAL_SKILLS, loaded.source)
        File(appRoot, ".harness/skills/worldbook").mkdirs()
        File(appRoot, ".harness/skills/worldbook/entries.json").writeText(
            """{"entries":[{"id":"a","title":"App","content":"a"}]}""")
        loaded = WorldBook.load(FileFs(workspace), fallbacks) as WorldBook.LoadResult.Loaded
        assertEquals(WorldBook.Source.APP_WORKSPACE, loaded.source)
        File(workspace, ".harness/skills/worldbook").mkdirs()
        File(workspace, ".harness/skills/worldbook/entries.json").writeText(
            """{"entries":[{"id":"w","title":"Ws","content":"w"}]}""")
        loaded = WorldBook.load(FileFs(workspace), fallbacks) as WorldBook.LoadResult.Loaded
        assertEquals(WorldBook.Source.WORKSPACE, loaded.source)
        assertEquals("w", loaded.book.entries.single().id)
    }

    @Test fun legacySharedFolderStoreIsFoundAndMissingListsSearchedPaths() {
        val workspace = tempDir(); val appRoot = tempDir(); val skills = tempDir()
        val shared = tempDir(); val legacy = tempDir()
        val fallbacks = WorldBook.fallbacks(appRoot, skills, shared, legacy)
        val missing = WorldBook.load(FileFs(workspace), fallbacks) as WorldBook.LoadResult.Missing
        assertEquals(5, missing.searchedPaths.size)
        assertTrue(missing.searchedPaths.any { it.contains("entries.json") })
        // Duplicate roots collapse instead of listing the same path twice.
        assertEquals(2, WorldBook.fallbacks(appRoot, appRoot.resolve("skills"), appRoot, appRoot).size)
        File(legacy, ".harness/skills/worldbook").mkdirs()
        File(legacy, ".harness/skills/worldbook/entries.json").writeText(
            """{"entries":[{"id":"old","title":"Legacy","content":"old"}]}""")
        val loaded = WorldBook.load(FileFs(workspace), fallbacks) as WorldBook.LoadResult.Loaded
        assertEquals(WorldBook.Source.LEGACY_SHARED_FOLDER, loaded.source)
        assertEquals("old", loaded.book.entries.single().id)
        File(shared, ".harness/skills/worldbook").mkdirs()
        File(shared, ".harness/skills/worldbook/entries.json").writeText(
            """{"entries":[{"id":"new","title":"Shared","content":"new"}]}""")
        val sharedLoaded = WorldBook.load(FileFs(workspace), fallbacks) as WorldBook.LoadResult.Loaded
        assertEquals(WorldBook.Source.SHARED_FOLDER, sharedLoaded.source)
    }

    @Test fun invalidWorkspaceStoreDoesNotFallThrough() {
        val workspace = tempDir(); val appRoot = tempDir(); val skills = tempDir()
        File(workspace, ".harness/skills/worldbook").mkdirs()
        File(workspace, ".harness/skills/worldbook/entries.json").writeText("{broken")
        File(appRoot, ".harness/skills/worldbook").mkdirs()
        File(appRoot, ".harness/skills/worldbook/entries.json").writeText(
            """{"entries":[{"id":"a","title":"App","content":"a"}]}""")
        assertTrue(WorldBook.load(FileFs(workspace), WorldBook.fallbacks(appRoot, skills))
            is WorldBook.LoadResult.Failed)
    }

    @Test fun blankAndParsedEmptyStoresFallThrough() {
        val workspace = tempDir(); val appRoot = tempDir(); val skills = tempDir()
        val fallbacks = WorldBook.fallbacks(appRoot, skills)
        writeEntries(workspace, ".harness/skills/worldbook/entries.json", "  \n")
        writeEntries(appRoot, ".harness/skills/worldbook/entries.json", """{"entries":[]}""")
        writeEntries(skills, "worldbook/entries.json",
            """{"entries":[{"id":"g","title":"Global","content":"g"}]}""")
        var loaded = WorldBook.load(FileFs(workspace), fallbacks) as WorldBook.LoadResult.Loaded
        assertEquals(WorldBook.Source.GLOBAL_SKILLS, loaded.source)
        assertEquals("g", loaded.book.entries.single().id)
        // A store whose entries all parse away (blank content) is empty
        // for resolution too, not a shadow over the real store.
        writeEntries(workspace, ".harness/skills/worldbook/entries.json",
            """{"entries":[{"id":"blank","title":"Blank","content":"  "}]}""")
        loaded = WorldBook.load(FileFs(workspace), fallbacks) as WorldBook.LoadResult.Loaded
        assertEquals(WorldBook.Source.GLOBAL_SKILLS, loaded.source)
    }

    @Test fun allEmptyStoresReturnFirstEmptySaveTarget() {
        val workspace = tempDir(); val appRoot = tempDir(); val skills = tempDir()
        val fallbacks = WorldBook.fallbacks(appRoot, skills)
        val workspaceFile = writeEntries(workspace, ".harness/skills/worldbook/entries.json",
            """{"version":2,"character_cards":{"alice":{"name":"Alice"}},"groups":[]}""")
        writeEntries(appRoot, ".harness/skills/worldbook/entries.json", "")
        writeEntries(skills, "worldbook/entries.json", """{"entries":[]}""")
        var loaded = WorldBook.load(FileFs(workspace), fallbacks) as WorldBook.LoadResult.Loaded
        assertEquals(WorldBook.Source.WORKSPACE, loaded.source)
        assertEquals(workspaceFile.absolutePath, loaded.file?.absolutePath)
        assertTrue(loaded.book.entries.isEmpty())
        assertEquals("Alice", loaded.book.characterCards["alice"])
        // A blank first store is still the save target when all are empty.
        writeEntries(workspace, ".harness/skills/worldbook/entries.json", " \n")
        loaded = WorldBook.load(FileFs(workspace), fallbacks) as WorldBook.LoadResult.Loaded
        assertEquals(WorldBook.Source.WORKSPACE, loaded.source)
        assertEquals(workspaceFile.absolutePath, loaded.file?.absolutePath)
        assertTrue(loaded.book.entries.isEmpty())
    }

    @Test fun invalidOrOversizedAfterEmptyFailsClosed() {
        val workspace = tempDir(); val appRoot = tempDir(); val skills = tempDir()
        val fallbacks = WorldBook.fallbacks(appRoot, skills)
        writeEntries(workspace, ".harness/skills/worldbook/entries.json", "")
        writeEntries(appRoot, ".harness/skills/worldbook/entries.json", "{broken")
        writeEntries(skills, "worldbook/entries.json",
            """{"entries":[{"id":"g","title":"Global","content":"g"}]}""")
        assertTrue(WorldBook.load(FileFs(workspace), fallbacks)
            is WorldBook.LoadResult.Failed)
        writeEntries(appRoot, ".harness/skills/worldbook/entries.json",
            "x".repeat(4_000_001))
        assertTrue(WorldBook.load(FileFs(workspace), fallbacks)
            is WorldBook.LoadResult.Failed)
    }

    @Test fun atomicSaveWritesBackup() {
        val dir = tempDir(); val file = File(dir, "entries.json")
        file.writeText("""{"entries":[]}""")
        val book = WorldBook.upsertEntry(WorldBook.Book(), WorldBook.Entry(
            id = "x", title = "X", content = "x",
            groupId = WorldBook.UNGROUPED_ID, groupPath = ""))
        val backup = WorldBook.saveAtomic(file, book, now = "2026-12-19T12:00:00Z")
        assertTrue(backup!!.isFile)
        assertEquals("x", WorldBook.parse(file.readText()).entries.single().id)
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test fun doctrineHeadingTitleMigratesToRealTitle() {
        // Dec 23, 2026 screenshot fixture.
        val heading = "REPO-FIRST CODING DOCTRINE - ALWAYS ACTIVE " +
            "(2026-11-11, user order: close the distance)"
        val entry = WorldBook.Entry(
            id = "wb_mwd057ac_5jao9y", title = heading,
            keywords = listOf("code", "build", "repo", "gradle"),
            content = heading + "\nBody stays exactly as authored.",
            groupId = "ungrouped", groupPath = "Ungrouped", enabled = true)
        val migrated = WorldBook.migrateNames(WorldBook.Book(entries = listOf(entry)))
        val out = migrated.entries.single()
        assertEquals("Repo-First Coding", out.title)
        assertEquals(entry.content, out.content)
        assertEquals(entry.keywords, out.keywords)
        assertEquals(entry.id, out.id)
        assertEquals(entry.enabled, out.enabled)
        assertTrue(out.extra.containsKey("original_title"))
        // Idempotent, and round trips through serialize and parse.
        assertEquals(migrated, WorldBook.migrateNames(migrated))
        val reparsed = WorldBook.parse(WorldBook.serialize(migrated)).entries.single()
        assertEquals("Repo-First Coding", reparsed.title)
        assertEquals(entry.content, reparsed.content)
        // Validation rejects the heading as a title, accepts the real one.
        assertTrue(WorldBook.validateEntry(entry).any { it.contains("short real name") })
        assertTrue(WorldBook.validateEntry(out).none { it.contains("Title") })
        // Duplicate derived titles dedupe deterministically.
        val two = WorldBook.migrateNames(WorldBook.Book(entries = listOf(
            entry, entry.copy(id = "wb_other"))))
        assertEquals(listOf("Repo-First Coding", "Repo-First Coding 2"),
            two.entries.map { it.title }.sorted())
    }
}

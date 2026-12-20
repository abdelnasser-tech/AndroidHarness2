package com.androidharness.app.data

import com.androidharness.app.skills.SkillStore
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MassTransferTest {
    private fun skill(name: String, body: String = "Do the thing.") =
        "---\nname: $name\ndescription: Test skill $name\ncategory: test\n---\n$body\n"

    @Test fun skillBundleRoundTripExcludesSecrets() {
        val text = MassTransfer.exportSkills(listOf(
            MassTransfer.SkillEntry("alpha", content = skill("alpha"),
                files = mapOf("references/a.md" to "notes", "scripts/.env" to "SECRET=1",
                    "assets/api_key.txt" to "k")),
        ))
        assertFalse(text.contains("SECRET=1"))
        val (valid, invalid) = MassTransfer.parseSkills(text)
        assertEquals(0, invalid)
        assertEquals(setOf("references/a.md"), valid.single().files.keys)
    }

    @Test fun skillPreviewCountsConflictsAndInvalid() {
        val text = MassTransfer.exportSkills(listOf(
            MassTransfer.SkillEntry("alpha", content = skill("alpha")),
            MassTransfer.SkillEntry("beta", content = skill("beta")),
            MassTransfer.SkillEntry("broken", content = "no frontmatter"),
        ))
        val preview = MassTransfer.previewSkills(text, setOf("alpha"), setOf("beta"))
        assertEquals(3, preview.total)
        assertEquals(1, preview.newCount)
        assertEquals(1, preview.conflictCount)
        assertEquals(1, preview.invalidCount)
        assertTrue(preview.note.contains("shadow"))
    }

    @Test fun skillImportModesAndBackup() {
        val root = Files.createTempDirectory("mass-skills").toFile()
        try {
            val user = File(root, "skills").apply { mkdirs() }
            val store = SkillStore(emptyMap(), user, { null }, { emptySet() })
            store.saveUser(skill("alpha", "Old body."))
            val entries = listOf(
                MassTransfer.SkillEntry("alpha", content = skill("alpha", "New body.")),
                MassTransfer.SkillEntry("beta", content = skill("beta"),
                    files = mapOf("references/b.md" to "bee")),
            )
            val skipped = store.importEntries(entries, MassImportMode.SKIP_DUPLICATES)
            assertEquals(1, skipped.imported); assertEquals(1, skipped.skipped)
            assertTrue(skipped.backup.isNotBlank() && File(skipped.backup).isDirectory)
            assertTrue(File(user, "alpha/SKILL.md").readText().contains("Old body"))
            assertEquals("bee", File(user, "beta/references/b.md").readText())

            val merged = store.importEntries(entries, MassImportMode.MERGE)
            assertEquals(2, merged.imported)
            assertTrue(File(user, "alpha/SKILL.md").readText().contains("New body"))

            val replaced = store.importEntries(entries.take(1), MassImportMode.REPLACE)
            assertEquals(1, replaced.imported)
            assertFalse(File(user, "beta").exists())
            assertTrue(File(user, "alpha/SKILL.md").exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun memoryBundleStripsSessionAndPreviews() {
        val memory = BackupMemory(id = "m1", text = "Likes tea", sourceSessionId = "session-9")
        val text = MassTransfer.exportMemories(listOf(memory,
            BackupMemory(id = "m2", text = "Likes coffee")))
        assertFalse(text.contains("session-9"))
        val preview = MassTransfer.previewMemories(text, setOf("m1"),
            setOf(MemoryMatch.key("Likes coffee")))
        assertEquals(2, preview.total)
        assertEquals(0, preview.newCount)
        assertEquals(1, preview.conflictCount)
        assertEquals(2, preview.duplicateCount)
        val (valid, invalid) = MassTransfer.parseMemories(text)
        assertEquals(2, valid.size); assertEquals(0, invalid)
    }

    @Test fun worldBookModes() {
        val current = WorldBook.parse("""{"version":2,"groups":[{"id":"g","name":"G","entries":[
            {"id":"a","title":"A","keywords":[],"content":"old a"},
            {"id":"b","title":"B","keywords":[],"content":"keep b"}]}]}""")
        val incoming = """{"version":2,"groups":[{"id":"g","name":"G","entries":[
            {"id":"a","title":"A","keywords":[],"content":"new a"},
            {"id":"c","title":"C","keywords":[],"content":"see c"}]}]}"""
        val preview = MassTransfer.previewWorldBook(incoming, current)
        assertEquals(1, preview.newCount); assertEquals(1, preview.conflictCount)

        val (merged, mergeResult) = MassTransfer.applyWorldBook(current, incoming, MassImportMode.MERGE)
        assertEquals(2, mergeResult.imported)
        assertEquals(setOf("a", "b", "c"), merged.entries.map { it.id }.toSet())
        assertEquals("new a", merged.entries.first { it.id == "a" }.content)

        val (skippedBook, skipResult) = MassTransfer.applyWorldBook(current, incoming, MassImportMode.SKIP_DUPLICATES)
        assertEquals(1, skipResult.imported); assertEquals(1, skipResult.skipped)
        assertEquals("old a", skippedBook.entries.first { it.id == "a" }.content)

        val (replaced, _) = MassTransfer.applyWorldBook(current, incoming, MassImportMode.REPLACE)
        assertEquals(setOf("a", "c"), replaced.entries.map { it.id }.toSet())

        val selected = MassTransfer.exportWorldBook(current, setOf("b"))
        assertTrue(selected.contains("keep b")); assertFalse(selected.contains("old a"))
    }
}

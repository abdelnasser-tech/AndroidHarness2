package com.androidharness.app.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FullBackupArchiveTest {

    @get:Rule val temp = TemporaryFolder()

    private class Collected : ChatBackupArchive.Visitor {
        var manifest: BackupManifest? = null
        val extras = mutableMapOf<String, String>()
        override suspend fun manifest(manifest: BackupManifest): Boolean { this.manifest = manifest; return true }
        override suspend fun extra(name: String, input: InputStream) {
            extras[name] = input.readBytes().decodeToString()
        }
    }

    private fun archive(block: ChatBackupArchive.Writer.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { out -> ChatBackupArchive.Writer(out).use(block) }.toByteArray()

    @Test fun `manifest extras and extra entries round-trip`() = runBlocking {
        val manifest = BackupManifest(
            exportedAt = 42,
            settings = true,
            appData = true,
            skills = 3,
            worldbookEntries = 5,
            plugins = 2,
            workspaceFiles = 2,
            workspaceBytes = 11,
            includesKeys = true,
            skipped = listOf("a huge file"),
        )
        val pluginFile = temp.newFile("plugin.js").apply { writeText("plugin-code") }
        val workspaceFile = temp.newFile("notes.md").apply { writeText("hello") }
        val bytes = archive {
            manifest(manifest)
            text(ChatBackupArchive.SETTINGS, """{"theme":"dark"}""")
            text(ChatBackupArchive.APPDATA, """{"onboarded":true}""")
            text(ChatBackupArchive.SKILLS, """[{"name":"review"}]""")
            text(ChatBackupArchive.WORLDBOOK, """{"entries":[]}""")
            text(ChatBackupArchive.PLUGINS, """[{"id":"p1"}]""")
            file("plugins-files/p1/plugin.js", pluginFile)
            file("workspace/notes.md", workspaceFile)
            file("workspace/sub/deep.txt", workspaceFile)
        }
        val seen = Collected()
        ChatBackupArchive.read(ByteArrayInputStream(bytes), seen)
        assertEquals(manifest, seen.manifest)
        assertEquals(
            mapOf(
                "settings.json" to """{"theme":"dark"}""",
                "appdata.json" to """{"onboarded":true}""",
                "skills.json" to """[{"name":"review"}]""",
                "worldbook.json" to """{"entries":[]}""",
                "plugins.json" to """[{"id":"p1"}]""",
                "plugins-files/p1/plugin.js" to "plugin-code",
                "workspace/notes.md" to "hello",
                "workspace/sub/deep.txt" to "hello",
            ),
            seen.extras,
        )
        // The preview path reads the same extras from the manifest alone.
        val previewed = ChatBackupArchive.readManifest(ByteArrayInputStream(bytes))
        assertTrue(previewed.settings)
        assertTrue(previewed.appData)
        assertEquals(3, previewed.skills)
        assertEquals(5, previewed.worldbookEntries)
        assertEquals(2, previewed.plugins)
        assertEquals(2, previewed.workspaceFiles)
        assertEquals(11L, previewed.workspaceBytes)
        assertTrue(previewed.includesKeys)
        assertEquals(listOf("a huge file"), previewed.skipped)
    }

    @Test fun `a manifest written before the extras existed still decodes with defaults`() = runBlocking {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(ChatBackupArchive.MANIFEST))
            zip.write("""{"format":"${ChatBackupArchive.FORMAT}","version":${ChatBackupArchive.VERSION},"exportedAt":7}""".toByteArray())
            zip.closeEntry()
        }
        val manifest = ChatBackupArchive.readManifest(ByteArrayInputStream(out.toByteArray()))
        assertEquals(7L, manifest.exportedAt)
        assertFalse(manifest.settings)
        assertFalse(manifest.appData)
        assertEquals(0, manifest.skills)
        assertEquals(0, manifest.worldbookEntries)
        assertEquals(0, manifest.plugins)
        assertEquals(0, manifest.workspaceFiles)
        assertEquals(0L, manifest.workspaceBytes)
        assertFalse(manifest.includesKeys)
        assertEquals(emptyList<String>(), manifest.skipped)
    }

    @Test fun `traversal and unknown extra entries are skipped, safe ones still arrive`() = runBlocking {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(ChatBackupArchive.MANIFEST))
            zip.write(ChatBackupArchive.json.encodeToString(BackupManifest.serializer(), BackupManifest()).toByteArray())
            zip.closeEntry()
            for (name in listOf(
                "workspace/../evil.txt",
                "workspace/sub/../../evil.txt",
                "plugins-files/../../evil.txt",
                "/workspace/absolute.txt",
                "workspace\\windows.txt",
                "workspace/",
                "workspace",
                "future-thing.json",
                "settings.json",
                "appdata.json",
                "workspace/ok.txt",
                "plugins-files/p1/ok.js",
            )) {
                zip.putNextEntry(ZipEntry(name)); zip.write("x".toByteArray()); zip.closeEntry()
            }
        }
        val seen = Collected()
        ChatBackupArchive.read(ByteArrayInputStream(out.toByteArray()), seen)
        assertEquals(
            setOf("settings.json", "appdata.json", "workspace/ok.txt", "plugins-files/p1/ok.js"),
            seen.extras.keys,
        )
    }

    @Test fun `the writer rejects unsafe entry paths`() {
        val file = temp.newFile("f.txt").apply { writeText("x") }
        for (name in listOf("../evil", "workspace/../evil", "/absolute", "workspace\\evil", "workspace//gap", "workspace/./dot", "", "a".repeat(1025))) {
            assertFalse(name, ChatBackupArchive.safeEntryPath(name))
            assertThrows(IllegalArgumentException::class.java) { archive { text(name, "x") } }
            assertThrows(IllegalArgumentException::class.java) { archive { file(name, file) } }
        }
        assertTrue(ChatBackupArchive.safeEntryPath("workspace/sub/notes.md"))
        assertTrue(ChatBackupArchive.safeEntryPath("settings.json"))
    }

    @Test fun `a visitor that ignores extras reads an everything archive as before`() = runBlocking {
        val bytes = archive {
            manifest(BackupManifest(settings = true, workspaceFiles = 1))
            text(ChatBackupArchive.SETTINGS, "{}")
            text("workspace/notes.md", "hello")
        }
        var sawManifest = false
        ChatBackupArchive.read(ByteArrayInputStream(bytes), object : ChatBackupArchive.Visitor {
            override suspend fun manifest(manifest: BackupManifest): Boolean { sawManifest = true; return true }
        })
        assertTrue(sawManifest)
    }
}

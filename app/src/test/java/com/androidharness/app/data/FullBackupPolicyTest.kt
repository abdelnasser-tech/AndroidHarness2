package com.androidharness.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class FullBackupPolicyTest {
    @get:Rule val temp = TemporaryFolder()

    private fun write(root: File, relative: String, text: String = "x"): File =
        File(root, relative).apply { parentFile?.mkdirs(); writeText(text) }

    @Test fun `workspace selection skips secrets and build folders`() {
        val root = temp.newFolder("workspace")
        write(root, "notes.md")
        write(root, ".harness/harness.json", "{}")
        write(root, "src/Main.kt")
        write(root, ".env", "SECRET=1")
        write(root, "config/credentials.json", "{}")
        write(root, ".ssh/id_ed25519", "key")
        write(root, ".git/config")
        write(root, "node_modules/pkg/index.js")
        write(root, "app/build/output.apk")
        write(root, "__pycache__/mod.pyc")

        val selection = FullBackupPolicy.selectWorkspaceFiles(root)
        assertEquals(
            listOf(".harness/harness.json", "notes.md", "src/Main.kt"),
            selection.files.map { it.first },
        )
        assertTrue(selection.skipped.any { it.startsWith(".env") })
        assertTrue(selection.skipped.any { it.startsWith(".git/") })
        assertTrue(selection.totalSkipped >= 6)
    }

    @Test fun `workspace selection is deterministic and caps file and total size`() {
        val root = temp.newFolder("workspace")
        write(root, "b.txt", "12345")
        write(root, "a.txt", "12345")
        write(root, "big.bin", "1234567890")
        write(root, "c.txt", "12345")

        val first = FullBackupPolicy.selectWorkspaceFiles(root, maxFileBytes = 8, maxTotalBytes = 12)
        val second = FullBackupPolicy.selectWorkspaceFiles(root, maxFileBytes = 8, maxTotalBytes = 12)
        // Sorted fill: a.txt and b.txt fit the 12 byte cap, c.txt does not,
        // big.bin is over the per-file cap.
        assertEquals(listOf("a.txt", "b.txt"), first.files.map { it.first })
        assertEquals(first.files.map { it.first }, second.files.map { it.first })
        assertEquals(first.skipped, second.skipped)
        assertTrue(first.skipped.any { it.startsWith("big.bin") })
        assertTrue(first.skipped.any { it.startsWith("c.txt") })
    }

    @Test fun `workspace selection does not follow symlinks`() {
        val root = temp.newFolder("workspace")
        val outside = temp.newFolder("outside")
        write(outside, "secret.txt")
        write(root, "kept.txt")
        val linkCreated = runCatching {
            Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath())
            Files.createSymbolicLink(File(root, "link.txt").toPath(), File(outside, "secret.txt").toPath())
        }.isSuccess
        if (!linkCreated) return // Filesystem without symlink support; nothing to prove.
        val selection = FullBackupPolicy.selectWorkspaceFiles(root)
        assertEquals(listOf("kept.txt"), selection.files.map { it.first })
    }

    @Test fun `missing workspace root selects nothing`() {
        val selection = FullBackupPolicy.selectWorkspaceFiles(File(temp.root, "nope"))
        assertTrue(selection.files.isEmpty())
        assertEquals(0, selection.totalSkipped)
    }

    @Test fun `restore path guard rejects traversal and absolute paths`() {
        val root = temp.newFolder("workspace")
        assertTrue(FullBackupPolicy.isSafeRelativePath("a/b.txt"))
        assertFalse(FullBackupPolicy.isSafeRelativePath("../outside.txt"))
        assertFalse(FullBackupPolicy.isSafeRelativePath("a/../../outside.txt"))
        assertFalse(FullBackupPolicy.isSafeRelativePath("/etc/passwd"))
        assertFalse(FullBackupPolicy.isSafeRelativePath("a\\b.txt"))
        assertFalse(FullBackupPolicy.isSafeRelativePath(""))
        assertNotNull(FullBackupPolicy.resolveInside(root, "a/b.txt"))
        assertNull(FullBackupPolicy.resolveInside(root, "../outside.txt"))
        assertNull(FullBackupPolicy.resolveInside(root, "a/../../outside.txt"))
    }

    @Test fun `original AndroidHarness shaped settings backup decodes with AH2 defaults`() {
        // Upstream-shaped: no AH2-only fields (granularColors, thinkingOrb,
        // metaCacheRetention24h, memoryTailCapChars, worldBookEnabled,
        // functionalModels), plus fields this build does not know.
        val text = """
            {
              "version": 1,
              "upstreamOnlyField": true,
              "settings": {
                "themeMode": "DARK",
                "activeProviderId": "provider-1",
                "activeModel": "some-model",
                "upstreamSetting": "ignored"
              },
              "providers": [
                {
                  "config": {
                    "id": "provider-1",
                    "name": "Upstream Provider",
                    "type": "OPENAI_COMPAT",
                    "baseUrl": "https://example.com/v1",
                    "model": "some-model"
                  },
                  "customModels": [],
                  "apiKey": null
                }
              ],
              "servers": [],
              "searchKeys": {},
              "memories": []
            }
        """.trimIndent()
        val decoded = SettingsBackup.decodeText(text)
        assertEquals("provider-1", decoded.providers.single().config.id)
        assertEquals(ThemeMode.DARK, decoded.settings.themeMode)
        // AH2-only fields fall back to their defaults.
        assertEquals(GranularColorOverrides(), decoded.settings.granularColors)
        assertEquals(ThinkingOrbStyle.RIBBON, decoded.settings.thinkingOrb)
        assertTrue(decoded.settings.metaCacheRetention24h)
        assertEquals(0, decoded.settings.memoryTailCapChars)
        assertTrue(decoded.settings.worldBookEnabled)
        assertTrue(decoded.settings.functionalModels.isEmpty)
    }

    @Test fun `minimal settings backup decodes`() {
        val decoded = SettingsBackup.decodeText("""{"settings":{}}""")
        assertEquals(SettingsBackupFile.VERSION, decoded.version)
        assertTrue(decoded.providers.isEmpty())
        assertTrue(decoded.servers.isEmpty())
    }

    @Test fun `functional models scrub and remap keep audio voice preset`() {
        val config = FunctionalModelsConfig(
            models = mapOf(
                "memory" to FunctionalModelConfig(providerId = "old-1", model = "m1"),
                "vision" to FunctionalModelConfig(providerId = "gone", model = "m2"),
                "audio" to FunctionalModelConfig(providerId = "groq", model = "whisper"),
            ),
            fallbacks = mapOf(
                "memory" to listOf(
                    FunctionalModelConfig(providerId = "old-1", model = "m1"),
                    FunctionalModelConfig(providerId = "gone", model = "m2"),
                ),
                "audio" to listOf(FunctionalModelConfig(providerId = "edge")),
            ),
        )
        val scrubbed = SettingsBackupPolicy.scrubFunctionalModels(config) { it == "old-1" }
        assertEquals("old-1", scrubbed.models.getValue("memory").providerId)
        assertNull(scrubbed.models.getValue("vision").providerId)
        assertEquals("groq", scrubbed.models.getValue("audio").providerId)
        assertEquals(1, scrubbed.fallbacks.getValue("memory").size)
        assertEquals(1, scrubbed.fallbacks.getValue("audio").size)

        val remapped = SettingsBackupPolicy.remapFunctionalModels(config, mapOf("old-1" to "new-9"))
        assertEquals("new-9", remapped.models.getValue("memory").providerId)
        assertNull(remapped.models.getValue("vision").providerId)
        assertEquals("groq", remapped.models.getValue("audio").providerId)
        assertEquals(listOf("new-9"), remapped.fallbacks.getValue("memory").map { it.providerId })
    }
}

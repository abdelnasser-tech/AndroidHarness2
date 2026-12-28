package com.androidharness.app.data

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ImageData
import com.androidharness.app.core.ImagePayloadValidator
import com.androidharness.app.core.ImageRef
import com.androidharness.app.core.Role
import com.androidharness.app.core.applyProviderImageEvictions
import com.androidharness.app.core.providerEvictionPlaceholder
import com.androidharness.app.core.ProviderImageEviction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

class ProviderImageEvictionsTest {

    private fun tempDir(): File = Files.createTempDirectory("provider-evictions").toFile()

    @Test fun `eviction persists per chat across store instances and replay is identical`() {
        val dir = tempDir()
        try {
            // Original stored image: an eviction must never delete it.
            val original = File(dir, "shot.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val image = ImageData("image/png",
                Base64.getEncoder().encodeToString(byteArrayOf(9, 8, 7)))
            val hash = ImagePayloadValidator.payloadHash(image)
            val eviction = ProviderImageEviction(hash, 0,
                providerEvictionPlaceholder(hash, 0))
            assertTrue(ProviderImageEvictionStore(dir).record("chat-a", eviction))
            // Restart: a fresh store instance reads the same record.
            val loaded = ProviderImageEvictionStore(dir).load("chat-a")
            assertEquals(listOf(eviction), loaded)
            // Per chat: another chat sees nothing.
            assertTrue(ProviderImageEvictionStore(dir).load("chat-b").isEmpty())
            // No timestamp, random id, raw path, or raw session id on disk.
            val stored = File(dir, ProviderImageEvictionStore.DIR)
                .listFiles()!!.single()
            assertFalse(stored.name.contains("chat-a"))
            val raw = stored.readText()
            assertFalse(raw.contains(dir.absolutePath))
            assertFalse(raw.contains("shot.png"))
            assertFalse(Regex("\\d{4}-\\d{2}-\\d{2}").containsMatchIn(raw))
            assertFalse(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}")
                .containsMatchIn(eviction.placeholder))
            // Replay on fresh history is byte-identical every time.
            fun history() = listOf(ChatMessage(Role.USER, "look",
                images = listOf(ImageRef("shot.png", "image/png",
                    workspacePath = "Pictures/shot.png")),
                imageData = listOf(image)))
            val first = applyProviderImageEvictions(history(), loaded)
            val second = applyProviderImageEvictions(history(),
                ProviderImageEvictionStore(dir).load("chat-a"))
            assertEquals(first, second)
            assertEquals("look\n" + eviction.placeholder, first.single().text)
            assertFalse(first.single().text.contains("Pictures"))
            assertTrue(first.single().imageData.isEmpty())
            assertTrue(first.single().images.isEmpty())
            // Original file untouched.
            assertTrue(original.isFile)
            assertEquals(listOf<Byte>(1, 2, 3), original.readBytes().toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `first placeholder wins and fork copy inherits evictions`() {
        val dir = tempDir()
        try {
            val hash = "a".repeat(64)
            val first = ProviderImageEviction(hash, 2,
                providerEvictionPlaceholder(hash, 2))
            val store = ProviderImageEvictionStore(dir)
            assertTrue(store.record("chat-a", first))
            // Same slot recorded again keeps the first placeholder,
            // so already-sent history bytes never change.
            assertTrue(store.record("chat-a",
                first.copy(placeholder = "[different placeholder]")))
            assertEquals(listOf(first), store.load("chat-a"))
            store.copySession("chat-a", "chat-fork")
            assertEquals(listOf(first),
                ProviderImageEvictionStore(dir).load("chat-fork"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `malformed lines are ignored`() {
        val dir = tempDir()
        try {
            val hash = "b".repeat(64)
            val good = ProviderImageEviction(hash, 0,
                providerEvictionPlaceholder(hash, 0))
            val store = ProviderImageEvictionStore(dir)
            store.record("chat-a", good)
            val file = File(dir, ProviderImageEvictionStore.DIR)
                .listFiles()!!.single()
            file.appendText("not-a-hash\t0\t[bad]\n$hash\tnotanint\t[bad]\n\n")
            assertEquals(listOf(good), ProviderImageEvictionStore(dir).load("chat-a"))
        } finally {
            dir.deleteRecursively()
        }
    }
}

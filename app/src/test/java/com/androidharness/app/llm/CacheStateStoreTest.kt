package com.androidharness.app.llm

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheStateStoreTest {

    @Test
    fun `flush persists and reload survives clear`() {
        val dir = Files.createTempDirectory("cache-state-test").toFile()
        val file = File(dir, "state.tsv")
        try {
            CacheStateStore.installFile(file)
            CacheStateStore.put("downgrade|a", "2", nowMs = 1_000L)
            CacheStateStore.put("sticky|b", "key-one", nowMs = 2_000L)
            CacheStateStore.flushPersist()
            assertTrue(file.isFile && file.length() > 0)
            // Simulate process death: clear flushes, reinstall reloads.
            CacheStateStore.clearForTest()
            CacheStateStore.installFile(file)
            assertEquals("2", CacheStateStore.get("downgrade|a"))
            assertEquals("key-one", CacheStateStore.get("sticky|b"))
            assertEquals("2", CacheStateStore.getFresh("downgrade|a", 10_000L, nowMs = 5_000L))
            assertNull(CacheStateStore.getFresh("downgrade|a", 10_000L, nowMs = 500L))
        } finally {
            CacheStateStore.clearForTest()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `debounced write lands without flush and coalesces bursts`() {
        val dir = Files.createTempDirectory("cache-state-test").toFile()
        val file = File(dir, "state.tsv")
        try {
            CacheStateStore.installFile(file)
            repeat(20) { CacheStateStore.put("k$it", "v$it", nowMs = 1_000L + it) }
            // In-memory is authoritative immediately.
            assertEquals("v19", CacheStateStore.get("k19"))
            val deadline = System.currentTimeMillis() + 5_000L
            var landed = false
            while (System.currentTimeMillis() < deadline) {
                if (file.isFile && file.readText().lines().count { it.isNotBlank() } == 20) {
                    landed = true
                    break
                }
                Thread.sleep(25L)
            }
            assertTrue("debounced persist did not land", landed)
        } finally {
            CacheStateStore.clearForTest()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `removePrefix reset is durable immediately`() {
        val dir = Files.createTempDirectory("cache-state-test").toFile()
        val file = File(dir, "state.tsv")
        try {
            CacheStateStore.installFile(file)
            CacheStateStore.put("downgrade|a", "2", nowMs = 1_000L)
            CacheStateStore.put("sticky|b", "key-one", nowMs = 1_000L)
            CacheStateStore.flushPersist()
            CacheStateStore.removePrefix("downgrade|")
            // No flush call: the reset itself must have persisted, so
            // a death here cannot resurrect the cleared entry.
            CacheStateStore.clearForTest()
            CacheStateStore.installFile(file)
            assertNull(CacheStateStore.get("downgrade|a"))
            assertEquals("key-one", CacheStateStore.get("sticky|b"))
        } finally {
            CacheStateStore.clearForTest()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `persist failure is logged not thrown and memory stays authoritative`() {
        val dir = Files.createTempDirectory("cache-state-test").toFile()
        // Target is a directory: every write fails.
        val file = File(dir, "state.tsv").apply { mkdirs() }
        try {
            CacheStateStore.installFile(file)
            CacheStateStore.put("downgrade|a", "2", nowMs = 1_000L)
            CacheStateStore.flushPersist()
            assertEquals("2", CacheStateStore.get("downgrade|a"))
        } finally {
            CacheStateStore.clearForTest()
            dir.deleteRecursively()
        }
    }
}

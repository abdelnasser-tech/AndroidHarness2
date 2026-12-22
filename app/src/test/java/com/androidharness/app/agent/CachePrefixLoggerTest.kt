package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CachePrefixLoggerTest {

    private fun history() = listOf(
        ChatMessage(Role.USER, "goal"),
        ChatMessage(Role.ASSISTANT, "working"),
    )

    @Test fun `persisted snapshot survives restart beyond the old 32 session cap`() {
        val dir = Files.createTempDirectory("cache-prefix").toFile()
        try {
            CachePrefixLogger.resetMemoryForTest()
            CachePrefixLogger.init(dir)
            // More main sessions than the old shared-TSV cap of 32: the
            // first session's snapshot must still be on disk after a
            // restart, not evicted by later sessions.
            repeat(40) { i ->
                CachePrefixLogger.record("session-$i", "sys-$i", emptyList(), history(),
                    identity = "id1")
            }
            CachePrefixLogger.resetMemoryForTest()
            CachePrefixLogger.init(dir)
            val label = CachePrefixLogger.prepare(
                "session-0", "sys-0", emptyList(), history(), identity = "id1").label
            assertEquals("firstRequestRestart+none", label)
            // A changed prefix after restart is named, not hidden behind
            // a missing snapshot.
            val changed = CachePrefixLogger.prepare(
                "session-1", "sys-changed", emptyList(), history(), identity = "id1").label
            assertTrue(changed, changed.startsWith("firstRequestPrefixChanged"))
        } finally {
            CachePrefixLogger.resetMemoryForTest()
            dir.deleteRecursively()
        }
    }

    @Test fun `evicted image keys persist for restart replay only`() {
        val dir = Files.createTempDirectory("cache-prefix-evict").toFile()
        try {
            CachePrefixLogger.resetMemoryForTest()
            CachePrefixLogger.init(dir)
            val stamped = ChatMessage(Role.TOOL, "shot", toolCallId = "c1",
                images = listOf(com.androidharness.app.core.ImageRef(
                    "shot.png", "image/png", evictedBase64Chars = 300_000)))
            val kept = ChatMessage(Role.TOOL, "shot2", toolCallId = "c2",
                imageData = listOf(com.androidharness.app.core.ImageData(
                    "image/png", "abc")),
                images = listOf(com.androidharness.app.core.ImageRef(
                    "kept.png", "image/png")))
            CachePrefixLogger.record("session-evict", "sys", emptyList(),
                listOf(stamped, kept), identity = "id1")
            // Same process: boundary lives in working-copy stamps.
            assertEquals(null, CachePrefixLogger.restartEvictedImageKeys("session-evict"))
            CachePrefixLogger.resetMemoryForTest()
            CachePrefixLogger.init(dir)
            val keys = CachePrefixLogger.restartEvictedImageKeys("session-evict")
            assertEquals(ContextHygiene.evictedImageKeys(listOf(stamped, kept)), keys)
            assertEquals(1, keys?.size)
            // Unknown session: nothing to replay.
            assertEquals(null, CachePrefixLogger.restartEvictedImageKeys("nope"))
        } finally {
            CachePrefixLogger.resetMemoryForTest()
            dir.deleteRecursively()
        }
    }

    @Test fun `legacy shared tsv migrates to per session files`() {
        val dir = Files.createTempDirectory("cache-prefix-legacy").toFile()
        try {
            CachePrefixLogger.resetMemoryForTest()
            val snap = CachePrefixLogger.snapshot("sys", emptyList(), history(), identity = "id1")
            // Session hash is the logger's own hash of the session id;
            // recover it by recording once in a scratch dir is overkill,
            // so write the legacy row under a known hash and check the
            // migration split it into that session's file and removed
            // the shared TSV.
            val hash = "0123456789abcdef"
            File(dir, "cache-prefix-snapshots.tsv")
                .writeText(CachePrefixLogger.encodePersisted(hash, snap))
            CachePrefixLogger.init(dir)
            assertTrue(File(dir, "cache-prefix-snapshots/$hash.tsv").exists())
            assertTrue(!File(dir, "cache-prefix-snapshots.tsv").exists())
        } finally {
            CachePrefixLogger.resetMemoryForTest()
            dir.deleteRecursively()
        }
    }
}

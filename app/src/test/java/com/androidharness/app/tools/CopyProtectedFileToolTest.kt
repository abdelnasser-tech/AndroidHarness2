package com.androidharness.app.tools

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CopyProtectedFileToolTest {
    @Test fun sourceMustBeProtectedAbsolute() {
        CopyProtectedFileTool.validateSource("/data/data/com.example.app/databases/x.db")
        assertThrows(IllegalArgumentException::class.java) {
            CopyProtectedFileTool.validateSource("/sdcard/Download/x.db")
        }
        assertThrows(IllegalArgumentException::class.java) {
            CopyProtectedFileTool.validateSource("data/data/com.example.app/x")
        }
        assertThrows(IllegalArgumentException::class.java) {
            CopyProtectedFileTool.validateSource("/data/data/com.androidharness.app2/x")
        }
    }

    @Test fun destinationStaysInsideWorkspace() {
        val root = Files.createTempDirectory("ah2-copy").toFile()
        try {
            assertEquals(File(root, "out/x.db").canonicalFile,
                CopyProtectedFileTool.resolveDestination(root, "out/x.db"))
            assertThrows(IllegalArgumentException::class.java) {
                CopyProtectedFileTool.resolveDestination(root, "../escape.db")
            }
            assertThrows(IllegalArgumentException::class.java) {
                CopyProtectedFileTool.resolveDestination(root, "/data/data/com.example.app/x")
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun shellQuoteEscapesSingleQuotes() {
        assertEquals("'a'\\''b'", CopyProtectedFileTool.shellQuote("a'b"))
    }

    @Test fun namespaceFallbackIsExplicitUserZeroOnly() {
        assertEquals(
            listOf("/data/data/com.example.app/databases/x.db",
                "/proc/1/root/data/user/0/com.example.app/databases/x.db"),
            CopyProtectedFileTool.candidateSources("/data/data/com.example.app/databases/x.db"))
        assertEquals(
            listOf("/data/user/0/com.example.app/databases/x.db",
                "/proc/1/root/data/user/0/com.example.app/databases/x.db"),
            CopyProtectedFileTool.candidateSources("/data/user/0/com.example.app/databases/x.db"))
        // Other Android users: no namespace fallback.
        assertEquals(listOf("/data/user/10/com.example.app/databases/x.db"),
            CopyProtectedFileTool.candidateSources("/data/user/10/com.example.app/databases/x.db"))
        assertEquals(listOf("/data/user_de/10/com.example.app/x"),
            CopyProtectedFileTool.candidateSources("/data/user_de/10/com.example.app/x"))
    }

    @Test fun walShmSidecarsOptionalAndReportedWithCheckpointWarning() {
        val cmd = CopyProtectedFileTool.copyCommand(
            "/data/data/com.example.app/databases/x.db", "/ws/x.db", 10123, removeDest = false)
        assertTrue(cmd, cmd.contains("AH2_SIDECAR-wal=present"))
        assertTrue(cmd, cmd.contains("AH2_SIDECAR-wal=absent"))
        assertTrue(cmd, cmd.contains("AH2_SIDECAR-shm=absent"))
        assertTrue(cmd, cmd.contains("/proc/1/root/data/user/0/com.example.app/databases/x.db"))
        val absent = CopyProtectedFileTool.sidecarReport(
            "/data/data/com.example.app/databases/x.db",
            "AH2_RESOLVED_SOURCE=/proc/1/root/data/user/0/com.example.app/databases/x.db\n" +
                "AH2_SIDECAR-wal=absent\nAH2_SIDECAR-shm=absent\n")
        assertTrue(absent, absent.contains("-wal absent"))
        assertTrue(absent, absent.contains("without checkpointing"))
        assertTrue(absent, absent.contains("integrity_check"))
        val present = CopyProtectedFileTool.sidecarReport("/x/y.db",
            "AH2_SIDECAR-wal=present\nAH2_SIDECAR-shm=present\n")
        assertTrue(present, present.contains("-wal present"))
        assertEquals("", CopyProtectedFileTool.sidecarReport("/x/y.txt", ""))
    }

}

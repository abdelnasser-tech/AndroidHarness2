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
}

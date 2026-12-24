package com.androidharness.app.tools

import com.androidharness.app.data.FileVersion
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileHistoryToolsTest {
    private fun version(id: String, at: Long, deleted: Boolean = false) = FileVersion(
        id = id, sessionId = "chat", workspace = "ws", path = "a.txt",
        sha256 = if (deleted) "missing" else "ab".repeat(32),
        bytes = if (deleted) 0 else 3, createdAt = at, reason = "write", deleted = deleted,
    )

    @Test fun `listing names latest recovery and marks deletion rows`() {
        val out = fileHistoryListing("a.txt", listOf(
            version("del-id", 3000, deleted = true),
            version("new-id", 2000),
            version("old-id", 1000),
        ))
        assertTrue(out, out.contains("3 saved version(s) for a.txt, newest first"))
        assertTrue(out, out.contains("file_restore(path=\"a.txt\", version=\"latest\")"))
        assertTrue(out.lines().first { it.startsWith("del-id") }.contains("[deletion — not restorable]"))
        assertTrue(out.lines().first { it.startsWith("new-id") }.contains("[latest restorable]"))
        assertFalse(out.lines().first { it.startsWith("old-id") }.contains("[latest restorable]"))
    }

    @Test fun `listing states the 50 row cap instead of truncating silently`() {
        val many = (60 downTo 1).map { version("id-%02d".format(it), it * 1000L) }
        val out = fileHistoryListing("a.txt", many)
        assertTrue(out, out.contains("Showing the newest 50 of 60"))
        assertFalse(out.contains("id-01"))
    }

    @Test fun `empty and deletion-only listings give the next step`() {
        val empty = fileHistoryListing("a.txt", emptyList())
        assertTrue(empty, empty.contains("No saved versions for a.txt in this chat and workspace"))
        assertTrue(empty, empty.contains("do not retry the same call"))
        val deletions = fileHistoryListing("a.txt", listOf(version("del-id", 1000, deleted = true)))
        assertTrue(deletions, deletions.contains("none of them can be restored"))
        assertFalse(deletions.contains("version=\"latest\""))
    }
}

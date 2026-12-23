package com.androidharness.app.workspace

import com.androidharness.app.tools.ToolFailure
import java.io.File
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FileFsSymlinkTest {

    private fun withWorkspace(block: (root: File, outside: File) -> Unit) {
        val base = createTempDirectory("harness-symlink").toFile()
        try {
            val root = File(base, "workspace").apply { mkdirs() }
            val outside = File(base, "outside").apply { mkdirs() }
            block(root, outside)
        } finally {
            // deleteRecursively must not follow the links under test.
            base.walkBottomUp().forEach { runCatching { Files.deleteIfExists(it.toPath()) } }
        }
    }

    private fun assertBlocked(block: () -> Unit) {
        try {
            block()
            fail("expected the symlink escape to be blocked")
        } catch (e: ToolFailure) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("symbolic link"))
        }
    }

    @Test fun `symlink to an outside file cannot be read or written`() = withWorkspace { root, outside ->
        val secret = File(outside, "secret.txt").apply { writeText("top secret") }
        Files.createSymbolicLink(File(root, "link.txt").toPath(), secret.toPath())
        val fs = FileFs(root)
        assertBlocked { fs.resolve("link.txt") }
        assertBlocked { fs.resolve("link.txt").readText() }
        assertEquals("top secret", secret.readText())
    }

    @Test fun `symlinked directory escape is blocked for existing and new files`() = withWorkspace { root, outside ->
        File(outside, "data.txt").writeText("outside")
        Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
        val fs = FileFs(root)
        assertBlocked { fs.resolve("escape/data.txt") }
        assertBlocked { fs.resolve("escape/new.txt").writeText("pwned") }
        assertFalse(File(outside, "new.txt").exists())
    }

    @Test fun `relative symlink climbing out is blocked`() = withWorkspace { root, outside ->
        File(outside, "secret.txt").writeText("top secret")
        Files.createSymbolicLink(File(root, "rel.txt").toPath(),
            File("../outside/secret.txt").toPath())
        assertBlocked { FileFs(root).resolve("rel.txt") }
    }

    @Test fun `dangling symlink to outside cannot be created through`() = withWorkspace { root, outside ->
        Files.createSymbolicLink(File(root, "dangling.txt").toPath(),
            File(outside, "created.txt").toPath())
        assertBlocked { FileFs(root).resolve("dangling.txt").writeText("pwned") }
        assertFalse(File(outside, "created.txt").exists())
    }

    @Test fun `in-workspace symlinks still work for read write and new files`() = withWorkspace { root, _ ->
        val real = File(root, "real").apply { mkdirs() }
        File(real, "a.txt").writeText("hello")
        Files.createSymbolicLink(File(root, "alias").toPath(), real.toPath())
        Files.createSymbolicLink(File(root, "a-link.txt").toPath(), File(real, "a.txt").toPath())
        val fs = FileFs(root)
        assertEquals("hello", fs.resolve("alias/a.txt").readText())
        assertEquals("hello", fs.resolve("a-link.txt").readText())
        fs.resolve("a-link.txt").writeText("edited")
        assertEquals("edited", File(real, "a.txt").readText())
        fs.resolve("alias/new.txt").writeText("created")
        assertEquals("created", File(real, "new.txt").readText())
    }

    @Test fun `walk omits escaping symlinks but keeps in-workspace files`() = withWorkspace { root, outside ->
        File(root, "keep.txt").writeText("keep")
        File(outside, "secret.txt").writeText("top secret")
        Files.createSymbolicLink(File(root, "link.txt").toPath(), File(outside, "secret.txt").toPath())
        Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
        val found = FileFs(root).walk(".").filter { it.isFile }.map { it.relPath }.toList()
        assertTrue(found.toString(), found.any { it.endsWith("keep.txt") })
        assertFalse(found.toString(), found.any { it.contains("link.txt") || it.contains("secret") })
    }

    @Test fun `escaping link itself can be deleted without touching its target`() = withWorkspace { root, outside ->
        val secret = File(outside, "secret.txt").apply { writeText("top secret") }
        val link = File(root, "link.txt")
        Files.createSymbolicLink(link.toPath(), secret.toPath())
        // Reached via a directory listing, not resolve().
        val node = FileFs(root).resolve(".").list().single { it.name == "link.txt" }
        assertBlocked { node.readText() }
        assertTrue(node.delete())
        assertFalse(Files.isSymbolicLink(link.toPath()))
        assertEquals("top secret", secret.readText())
    }
}

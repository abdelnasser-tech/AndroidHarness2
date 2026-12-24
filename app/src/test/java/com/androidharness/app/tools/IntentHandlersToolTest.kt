package com.androidharness.app.tools

import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class IntentHandlersToolTest {

    private class StubWorkspace : WorkspaceFs {
        override val displayPath = "/test/workspace"
        override val shellRoot: File? = null
        override val isSaf: Boolean = false
        override fun resolve(path: String) = throw UnsupportedOperationException()
        override fun walk(path: String) = emptySequence<com.androidharness.app.workspace.FsNode>()
    }

    private val ctx = ToolContext(workspace = StubWorkspace())

    private fun handler(
        pkg: String = "app.gyrolet.mpvrx",
        cls: String = "app.gyrolet.mpvrx.ui.player.PlayerActivity",
        label: String = "mpvRx",
        priority: Int = 0,
        isDefault: Boolean = false,
    ) = IntentHandlerInfo(pkg, cls, label, priority, isDefault, enabled = true, exported = true)

    @Test fun `mkv extension resolves to matroska and dedupes repeated filters`() = runBlocking {
        var seen: Triple<String, String?, String?>? = null
        // Device case: dumpsys repeated the same PlayerActivity filter
        // block per match and exited 141 after 48.9s.
        val tool = IntentHandlersTool(query = { action, mime, scheme ->
            seen = Triple(action, mime, scheme)
            listOf(handler(), handler(), handler(priority = 5))
        })
        val result = tool.execute(buildJsonObject { put("extension", "mkv") }, ctx)
        assertTrue(result.output, result.ok)
        assertEquals("android.intent.action.VIEW", seen!!.first)
        assertEquals("video/x-matroska", seen!!.second)
        assertEquals("content", seen!!.third)
        assertTrue(result.output, result.output.contains("1 handler(s) for VIEW video/x-matroska (.mkv)"))
        assertEquals(result.output, 1, result.output.split("PlayerActivity").size - 1)
        assertTrue(result.output, result.output.contains("priority=5"))
    }

    @Test fun `default handler first and package filter applies`() = runBlocking {
        val tool = IntentHandlersTool(query = { _, _, _ ->
            listOf(
                handler(pkg = "org.videolan.vlc", cls = "org.videolan.vlc.StartActivity", label = "VLC"),
                handler(isDefault = true),
            )
        })
        val all = tool.execute(buildJsonObject { put("mime_type", "video/x-matroska") }, ctx).output
        assertTrue(all, all.indexOf("mpvRx") < all.indexOf("VLC"))
        assertTrue(all, all.contains("[default]"))
        val only = tool.execute(buildJsonObject {
            put("extension", ".mkv"); put("package_name", "org.videolan.vlc")
        }, ctx).output
        assertTrue(only, only.contains("VLC"))
        assertFalse(only, only.contains("mpvRx"))
    }

    @Test fun `unknown extension and bad mime fail plainly without shell fallback`() = runBlocking {
        val tool = IntentHandlersTool(
            query = { _, _, _ -> error("must not query") },
            mimeForExtension = { null },
        )
        val unknown = tool.execute(buildJsonObject { put("extension", "zzzqq") }, ctx)
        assertFalse(unknown.ok)
        assertTrue(unknown.output, unknown.output.contains("pass mime_type explicitly"))
        val bad = tool.execute(buildJsonObject { put("mime_type", "mkv") }, ctx)
        assertFalse(bad.ok)
        assertTrue(bad.output, bad.output.contains("not a MIME type"))
    }

    @Test fun `no handlers explains visibility instead of empty output`() = runBlocking {
        val tool = IntentHandlersTool(query = { _, _, _ -> emptyList() })
        val result = tool.execute(buildJsonObject { put("extension", "mkv") }, ctx)
        assertTrue(result.ok)
        assertTrue(result.output, result.output.contains("No installed app handles VIEW video/x-matroska"))
        assertTrue(result.output, result.output.contains("<queries>"))
    }

    @Test fun `metadata read-only and aliases resolve`() {
        val tool = IntentHandlersTool(query = { _, _, _ -> emptyList() })
        assertEquals("intent_handlers", tool.name)
        assertTrue(tool.isReadOnly)
        assertTrue(tool.description.contains("instead of dumpsys"))
        assertEquals("intent_handlers", ToolNameAliases.target("mime_handlers"))
        assertEquals("intent_handlers", ToolNameAliases.target("view-handlers"))
    }
}

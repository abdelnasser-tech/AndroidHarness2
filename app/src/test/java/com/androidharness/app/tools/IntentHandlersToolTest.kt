package com.androidharness.app.tools

import com.androidharness.app.workspace.WorkspaceFs
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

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
        enabled: Boolean = true,
        exported: Boolean = true,
        disabledReason: String? = null,
    ) = IntentHandlerInfo(pkg, cls, label, priority, isDefault, enabled, exported, disabledReason)

    @Test fun `mkv extension resolves to matroska and dedupes repeated filters`() = runBlocking {
        val calls = mutableListOf<List<Any?>>()
        // Device case: dumpsys repeated the same PlayerActivity filter
        // block per match and exited 141 after 48.9s.
        val tool = IntentHandlersTool(query = { action, mime, scheme, extension, resolveDefault ->
            calls += listOf(action, mime, scheme, extension, resolveDefault)
            listOf(handler(), handler(), handler(priority = 5))
        })
        val result = tool.execute(buildJsonObject { put("extension", "mkv") }, ctx)
        assertTrue(result.output, result.ok)
        // File handlers may declare content+mime, file+mime, or mime
        // only: all three variants are tried, default resolved on the
        // primary (content) variant only.
        assertEquals(
            listOf(
                listOf("android.intent.action.VIEW", "video/x-matroska", "content", "mkv", true),
                listOf("android.intent.action.VIEW", "video/x-matroska", "file", "mkv", false),
                listOf("android.intent.action.VIEW", "video/x-matroska", null, "mkv", false),
            ),
            calls,
        )
        assertTrue(result.output, result.output.contains("1 handler(s) for VIEW video/x-matroska (.mkv) scheme=content+file+type-only (1 usable)"))
        assertEquals(result.output, 1, result.output.split("PlayerActivity").size - 1)
        assertTrue(result.output, result.output.contains("priority=5"))
        assertTrue(result.output, result.output.contains("default: the only usable handler listed."))
    }

    @Test fun `file-only handler found by variant merge and default flag survives dedupe`() = runBlocking {
        val tool = IntentHandlersTool(query = { _, _, scheme, _, _ ->
            when (scheme) {
                // Primary variant: the default, at low priority.
                "content" -> listOf(handler(priority = 0, isDefault = true))
                // File-only handler plus a higher-priority repeat of the
                // default without the flag: merging must keep [default].
                "file" -> listOf(
                    handler(priority = 9),
                    handler(pkg = "org.example.fileonly", cls = "org.example.fileonly.Play", label = "FileOnly"),
                )
                else -> emptyList()
            }
        })
        val result = tool.execute(buildJsonObject { put("extension", "mkv") }, ctx)
        assertTrue(result.output, result.output.contains("2 handler(s)"))
        assertTrue(result.output, result.output.contains("FileOnly"))
        assertTrue(result.output, result.output.contains("[default]"))
        assertTrue(result.output, result.output.indexOf("mpvRx") < result.output.indexOf("FileOnly"))
        assertFalse(result.output, result.output.contains("chooser"))
    }

    @Test fun `default handler first and package filter applies`() = runBlocking {
        val tool = IntentHandlersTool(query = { _, _, scheme, _, _ ->
            if (scheme != "content") {
                emptyList()
            } else {
                listOf(
                    handler(pkg = "org.videolan.vlc", cls = "org.videolan.vlc.StartActivity", label = "VLC"),
                    handler(isDefault = true),
                )
            }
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

    @Test fun `disabled handlers counted tagged and sorted after usable`() = runBlocking {
        val tool = IntentHandlersTool(query = { _, _, scheme, _, _ ->
            if (scheme != "https") {
                emptyList()
            } else {
                listOf(
                    // Stale default preference for a disabled app must
                    // not lead the list or read as the chosen handler.
                    handler(
                        pkg = "org.example.oldbrowser", cls = "org.example.oldbrowser.Main",
                        label = "OldBrowser", priority = 100, isDefault = true,
                        enabled = false, disabledReason = "app disabled",
                    ),
                    handler(pkg = "org.example.browsera", cls = "org.example.browsera.Main", label = "BrowserA"),
                    handler(pkg = "org.example.browserb", cls = "org.example.browserb.Main", label = "BrowserB"),
                    handler(
                        pkg = "org.example.hidden", cls = "org.example.hidden.Main",
                        label = "Hidden", exported = false,
                    ),
                )
            }
        })
        val result = tool.execute(buildJsonObject {
            put("action", "VIEW"); put("scheme", "https")
        }, ctx)
        assertTrue(result.output, result.ok)
        assertTrue(result.output, result.output.contains("4 handler(s) for VIEW scheme=https (2 usable, 1 disabled, 1 not exported)"))
        assertTrue(result.output, result.output.contains("[disabled: app disabled]"))
        assertTrue(result.output, result.output.contains("[stale default]"))
        assertTrue(result.output, result.output.contains("[not exported]"))
        assertTrue(result.output, result.output.indexOf("BrowserA") < result.output.indexOf("OldBrowser"))
        // No usable default among several usable handlers: say chooser.
        assertTrue(result.output, result.output.contains("default: none listed"))
        assertTrue(result.output, result.output.contains("chooser"))
    }

    @Test fun `all disabled says no usable handler instead of implying one can open it`() = runBlocking {
        val tool = IntentHandlersTool(query = { _, _, scheme, _, _ ->
            if (scheme != "content") {
                emptyList()
            } else {
                listOf(
                    handler(enabled = false, disabledReason = "disabled until used"),
                )
            }
        })
        val result = tool.execute(buildJsonObject { put("extension", "mkv") }, ctx)
        assertTrue(result.output, result.output.contains("(0 usable, 1 disabled)"))
        assertTrue(result.output, result.output.contains("No usable handler"))
        assertTrue(result.output, result.output.contains("[disabled: disabled until used]"))
    }

    @Test fun `unknown extension and bad mime fail plainly without shell fallback`() = runBlocking {
        val tool = IntentHandlersTool(
            query = { _, _, _, _, _ -> error("must not query") },
            mimeForExtension = { null },
        )
        val unknown = tool.execute(buildJsonObject { put("extension", "zzzqq") }, ctx)
        assertFalse(unknown.ok)
        assertTrue(unknown.output, unknown.output.contains("pass mime_type explicitly"))
        val bad = tool.execute(buildJsonObject { put("mime_type", "mkv") }, ctx)
        assertFalse(bad.ok)
        assertTrue(bad.output, bad.output.contains("not a MIME type"))
        val badWildcard = tool.execute(buildJsonObject { put("mime_type", "*/mkv") }, ctx)
        assertFalse(badWildcard.ok)
        val badScheme = tool.execute(buildJsonObject { put("scheme", "ht tp") }, ctx)
        assertFalse(badScheme.ok)
        assertTrue(badScheme.output, badScheme.output.contains("not a URI scheme"))
        val badAction = tool.execute(buildJsonObject { put("action", "FROBNICATE") }, ctx)
        assertFalse(badAction.ok)
        assertTrue(badAction.output, badAction.output.contains("Unknown action"))
    }

    @Test fun `mime parameters stripped and dial defaults to tel scheme`() = runBlocking {
        val calls = mutableListOf<List<Any?>>()
        val tool = IntentHandlersTool(query = { action, mime, scheme, _, resolveDefault ->
            calls += listOf(action, mime, scheme, resolveDefault)
            emptyList()
        })
        tool.execute(buildJsonObject { put("mime_type", "Text/Plain; charset=utf-8") }, ctx)
        assertEquals("text/plain", calls.first()[1])
        calls.clear()
        val dial = tool.execute(buildJsonObject { put("action", "DIAL") }, ctx)
        assertEquals(
            listOf(listOf("android.intent.action.DIAL", null, "tel", true)),
            calls,
        )
        assertTrue(dial.output, dial.output.contains("No visible installed app handles DIAL scheme=tel"))
    }

    @Test fun `undeclared action carries visibility caveat`() = runBlocking {
        val tool = IntentHandlersTool(query = { _, _, _, _, _ -> emptyList() })
        val result = tool.execute(buildJsonObject {
            put("action", "com.example.action.CUSTOM")
        }, ctx)
        assertTrue(result.ok)
        assertTrue(result.output, result.output.contains("no <queries> declaration"))
        assertTrue(result.output, result.output.contains("may hide handlers"))
    }

    @Test fun `no handlers explains visibility instead of empty output`() = runBlocking {
        val tool = IntentHandlersTool(query = { _, _, _, _, _ -> emptyList() })
        val result = tool.execute(buildJsonObject { put("extension", "mkv") }, ctx)
        assertTrue(result.ok)
        assertTrue(result.output, result.output.contains("No visible installed app handles VIEW video/x-matroska"))
        assertTrue(result.output, result.output.contains("<queries>"))
    }

    @Test fun `manifest queries declare mime and scheme signatures without query all packages`() {
        val manifest = DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File("src/main/AndroidManifest.xml")).documentElement
        fun Element.children(tag: String): List<Element> {
            val nodes = getElementsByTagName(tag)
            return (0 until nodes.length).map { nodes.item(it) as Element }
        }
        fun Element.android(name: String): String =
            getAttributeNS("http://schemas.android.com/apk/res/android", name)
        val permissions = manifest.children("uses-permission").map { it.android("name") }
        assertFalse(permissions.toString(), "android.permission.QUERY_ALL_PACKAGES" in permissions)
        val signatures = manifest.children("queries").single().children("intent").map { intent ->
            val action = intent.children("action").single().android("name")
            val data = intent.children("data").firstOrNull()
            Triple(action, data?.android("mimeType").orEmpty(), data?.android("scheme").orEmpty())
        }.toSet()
        val expected = setOf(
            Triple("android.intent.action.VIEW", "*/*", ""),
            Triple("android.intent.action.VIEW", "", "*"),
            Triple("android.intent.action.SEND", "*/*", ""),
            Triple("android.intent.action.SEND_MULTIPLE", "*/*", ""),
            Triple("android.intent.action.EDIT", "*/*", ""),
            Triple("android.intent.action.EDIT", "", "*"),
            Triple("android.intent.action.SENDTO", "", "*"),
            Triple("android.intent.action.DIAL", "", "*"),
            Triple("android.intent.action.GET_CONTENT", "*/*", ""),
            Triple("android.intent.action.OPEN_DOCUMENT", "*/*", ""),
        )
        assertTrue(signatures.toString(), signatures.containsAll(expected))
    }

    @Test fun `metadata read-only and aliases resolve`() {
        val tool = IntentHandlersTool(query = { _, _, _, _, _ -> emptyList() })
        assertEquals("intent_handlers", tool.name)
        assertTrue(tool.isReadOnly)
        assertTrue(tool.description.contains("instead of dumpsys"))
        assertEquals("intent_handlers", ToolNameAliases.target("mime_handlers"))
        assertEquals("intent_handlers", ToolNameAliases.target("view-handlers"))
    }
}

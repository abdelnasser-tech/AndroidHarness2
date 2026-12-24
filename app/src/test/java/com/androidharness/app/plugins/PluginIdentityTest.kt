package com.androidharness.app.plugins

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginIdentityTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun record(
        version: String,
        revision: String,
        origin: PluginOrigin,
        name: String = "demo",
    ) = InstalledPlugin(
        id = "id-$name", name = name, version = version, description = "",
        origin = origin, revision = revision, scope = "global", scopeLabel = "Global",
        directory = "dir-$name", digest = "digest",
    )

    @Test fun missingVersionAndPlaceholderRevisionAreNotShownAsDeclared() {
        val claudeApi = record(
            "0.0.0", "719bc4d770751e89b8937629f83a2f87bcdef070",
            PluginOrigin("github", "anthropics/skills", "main", "",
                entry = """{"name":"claude-api","source":"./skills/claude-api"}""",
                marketplace = "anthropics/skills", name = "claude-api"),
            name = "claude-api",
        )
        assertNull(PluginIdentity.displayVersion(claudeApi))
        assertEquals("not declared", PluginIdentity.versionLabel(claudeApi))
        assertEquals("719bc4d", PluginAutoUpdatePolicy.shortRevision(claudeApi.revision))

        val context7 = record(
            "0.0.0", "config",
            PluginOrigin("mcp", """{"context7":{"type":"http","url":"https://mcp.context7.com/mcp"}}""",
                name = "context7"),
            name = "context7",
        )
        assertNull(PluginIdentity.displayVersion(context7))
        assertNull(PluginIdentity.displayRevision(context7))
        assertEquals("", PluginAutoUpdatePolicy.shortRevision(context7.revision))
        assertEquals("not recorded (MCP configuration source)", PluginIdentity.revisionLabel(context7))
        assertEquals("MCP server configuration", PluginIdentity.sourceTypeLabel(context7))
        val lines = PluginAutoUpdatePolicy.updateStatusLines(context7, 0).toMap()
        assertEquals("not declared", lines["Version"])
        assertEquals("MCP server configuration", lines["Source type"])
        assertTrue(lines.getValue("Installed revision").startsWith("not recorded"))
    }

    @Test fun inventoryLabelSharedByEnvStatusAndPluginsTool() {
        val claudeApi = record(
            "0.0.0", "719bc4d770751e89b8937629f83a2f87bcdef070",
            PluginOrigin("github", "anthropics/skills", "main", "",
                entry = """{"name":"claude-api","source":"./skills/claude-api"}""",
                marketplace = "anthropics/skills", name = "claude-api"),
            name = "claude-api",
        )
        val label = PluginIdentity.inventoryLabel(claudeApi)
        assertTrue(label.contains("version not declared"))
        assertTrue(label.contains("rev 719bc4d77075"))
        assertFalse(label.contains("0.0.0"))
        assertTrue(label.contains("update not checked"))
        val real = record("4.0.1", "319bb0f0123", PluginOrigin("github", "owner/repo"),
            name = "claude-session-driver")
            .copy(checkedAt = 123, lastUpdateResult = "up to date")
        val realLabel = PluginIdentity.inventoryLabel(real)
        assertTrue(realLabel.contains("claude-session-driver 4.0.1"))
        assertTrue(realLabel.contains("update: up to date"))
    }

    @Test fun explicitZeroVersionAndRealVersionRevisionStay() {
        val explicitEntry = record(
            "0.0.0", "abc123",
            PluginOrigin("github", "owner/repo", "main", "",
                entry = """{"name":"demo","version":"0.0.0"}""", name = "demo"),
        )
        assertEquals("0.0.0", PluginIdentity.displayVersion(explicitEntry))

        val explicitMcp = record(
            "0.0.0", "0.0.0",
            PluginOrigin("mcp", """{"demo":{"url":"https://example.test"}}""", "0.0.0", name = "demo"),
        )
        assertEquals("0.0.0", PluginIdentity.displayVersion(explicitMcp))

        val real = record(
            "4.1.1", "319bb0f0123456789abcdef0123456789abcdef",
            PluginOrigin("github", "owner/claude-session-driver", "main"),
            name = "claude-session-driver",
        )
        assertEquals("4.1.1", PluginIdentity.displayVersion(real))
        assertEquals("319bb0f", PluginAutoUpdatePolicy.shortRevision(real.revision))
    }

    @Test fun marketplaceMetadataVersionIsNotAssignedToPlugins() {
        val marketplace = Json.parseToJsonElement(
            """{"name":"anthropic-skills","metadata":{"version":"1.0.0","pluginRoot":"skills"},
                "plugins":[{"name":"claude-api","source":"./claude-api"},
                           {"name":"academy-guide","source":"./academy-guide"},
                           {"name":"discernment-nudge","source":"./discernment-nudge"},
                           {"name":"versioned","version":"2.0.0","source":"./versioned"}]}"""
        ) as JsonObject
        val listings = PluginMarketplaces.entries(
            marketplace,
            PluginOrigin("github", "anthropics/skills", "main"),
            "Anthropic skills",
        ).associateBy { it.name }
        assertNull(PluginIdentity.displayVersion(listings.getValue("claude-api")))
        assertNull(PluginIdentity.displayVersion(listings.getValue("academy-guide")))
        assertNull(PluginIdentity.displayVersion(listings.getValue("discernment-nudge")))
        assertEquals("2.0.0", PluginIdentity.displayVersion(listings.getValue("versioned")))
    }

    @Test fun marketplaceGitSourceKeepsItsShaPin() {
        val sha = "0123456789abcdef0123456789abcdef01234567"
        val marketplace = Json.parseToJsonElement(
            """{"name":"m","plugins":[
                {"name":"pinned","source":{"source":"git","url":"https://gitlab.example.com/team/pinned","sha":"$sha"}},
                {"name":"subdir","source":{"source":"git-subdir","url":"https://gitlab.example.com/team/sub","sha":"$sha","path":"plugins/sub"}}]}"""
        ) as JsonObject
        val listings = PluginMarketplaces.entries(marketplace, PluginOrigin("github", "owner/market", "main"), "M")
            .associateBy { it.name }
        // The sha is the pin the marketplace chose; dropping it would track
        // the default branch and auto-update past the reviewed commit.
        assertEquals(sha, listings.getValue("pinned").origin.ref)
        assertTrue(PluginAutoUpdatePolicy.isPinned(listings.getValue("pinned").origin))
        assertEquals(sha, listings.getValue("subdir").origin.ref)
    }

    @Test fun bundleWithoutVersionInspectsBlankAndExplicitZeroStays() {
        fun bundle(manifest: String): File {
            val root = tmp.newFolder()
            root.resolve("instructions.md").writeText("Do the thing.\n")
            root.resolve("plugin.json").writeText(manifest)
            return root
        }
        val missing = PluginManifest.inspect(bundle(
            """{"name":"demo","description":"Demo","instructions":["instructions.md"]}"""))
        assertEquals("", missing.version)
        val explicit = PluginManifest.inspect(bundle(
            """{"name":"demo","version":"0.0.0","description":"Demo","instructions":["instructions.md"]}"""))
        assertEquals("0.0.0", explicit.version)
    }

    @Test fun convertedBundleWithoutVersionWritesNoVersionField() {
        val root = tmp.newFolder()
        root.resolve(".claude-plugin").mkdirs()
        root.resolve(".claude-plugin/plugin.json").writeText(
            """{"name":"claude-api","description":"Docs","skills":"./skills"}""")
        val skill = root.resolve("skills/claude-api")
        skill.mkdirs()
        skill.resolve("SKILL.md").writeText("---\nname: claude-api\ndescription: Docs.\n---\nBody.\n")
        val result = PluginAdapter.adapt(root, PluginOrigin("github", "anthropics/skills", "main"), "claude-api")
        val manifest = result.root.resolve("plugin.json").readText()
        assertFalse(manifest, manifest.contains("\"version\""))
        assertEquals("", PluginManifest.inspect(result.root).version)
    }

    @Test fun envStatusLinesAreScopeAware() {
        val origin = PluginOrigin("github", "owner/repo")
        val active = record("1.0", "abc123", origin, name = "active")
            .copy(description = "Widget tools")
        val offHere = record("1.0", "abc123", origin, name = "offhere")
            .copy(projectOverrides = mapOf("project:x" to false))
        val onHere = record("1.0", "abc123", origin, name = "onhere")
            .copy(enabled = false, projectOverrides = mapOf("project:x" to true))
        val disabled = record("1.0", "abc123", origin, name = "disabled")
            .copy(enabled = false)
        val otherProject = record("1.0", "abc123", origin, name = "foreign")
            .copy(scope = "project:y", scopeLabel = "Other project")

        val lines = PluginIdentity.envStatusLines(
            listOf(active, offHere, onHere, disabled, otherProject), "project:x")
        assertEquals(3, lines.size)
        assertTrue(lines[0].startsWith("active here, use unprompted when relevant:"))
        assertTrue(lines[0].contains("active 1.0"))
        assertTrue(lines[0].contains("Widget tools"))
        assertTrue(lines[0].contains("onhere 1.0"))
        assertTrue(lines[0].contains("(enabled for this project)"))
        assertFalse(lines[0].contains("offhere"))
        assertTrue(lines[1].startsWith("installed but not active here, do not use:"))
        assertTrue(lines[1].contains("(disabled for this project)"))
        assertTrue(lines[1].contains("disabled 1.0"))
        assertEquals("1 installed only for other projects, not active here", lines[2])
        assertFalse(lines.joinToString().contains("foreign"))

        // No workspace known: only global plugins are proven applicable;
        // a project-scoped one is counted, never named active here.
        val unknown = PluginIdentity.envStatusLines(listOf(active, otherProject), null)
        assertTrue(unknown[0].startsWith("active here, use unprompted when relevant:"))
        assertTrue(unknown[0].contains("active 1.0"))
        assertFalse(unknown.joinToString().contains("foreign"))
        assertEquals(
            "1 installed for specific projects; workspace unknown here, not active here",
            unknown[1])

        // Chat section loads no plugin configuration: even a globally
        // enabled plugin and one enabled for the workspace scope must
        // never read as active here.
        val chat = PluginIdentity.envStatusLines(
            listOf(active, onHere, otherProject), "project:x", chatSection = true)
        assertEquals(1, chat.size)
        assertTrue(chat[0].startsWith(
            "not active in Chat (plugins apply in Code chats; do not use here):"))
        assertFalse(chat[0].contains("active here, use unprompted"))
        assertTrue(chat[0].contains("active 1.0"))
        assertTrue(chat[0].contains("foreign 1.0"))

        // Same state renders byte-identical lines (cache-stable tail).
        assertEquals(
            PluginIdentity.envStatusLines(listOf(active, offHere, otherProject), "project:x"),
            PluginIdentity.envStatusLines(listOf(active, offHere, otherProject), "project:x"))
        assertTrue(PluginIdentity.envStatusLines(emptyList(), "project:x").isEmpty())
    }
}

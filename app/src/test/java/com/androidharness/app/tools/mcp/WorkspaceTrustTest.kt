package com.androidharness.app.tools.mcp

import com.androidharness.app.config.ConfigAgent
import com.androidharness.app.config.ConfigCommandHook
import com.androidharness.app.config.ConfigFile
import com.androidharness.app.config.ConfigPluginSummary
import com.androidharness.app.config.ConfigReference
import com.androidharness.app.skills.SkillStore
import com.androidharness.app.workspace.FileFs
import com.androidharness.app.config.ConfigLanguageServer
import com.androidharness.app.config.ConfigPlugin
import com.androidharness.app.config.HarnessConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.File
import java.nio.file.Files
import org.junit.Test

class WorkspaceTrustTest {

    private val files = McpServerConfig(name = "files", command = "npx", args = listOf("-y", "srv"))
    private val lint = ConfigPlugin("lint", "hook()", setOf("tool.before"),
        listOf(ConfigCommandHook("tool.before", "./check.sh")), root = "/ws/.harness/plugins/lint")
    private val lintLsp = ConfigLanguageServer("lint:ts", "lint", "tsls", listOf("--stdio"), mapOf(".ts" to "typescript"), emptyMap(), "/ws")
    private val config = HarnessConfig(servers = listOf(files), plugins = listOf(lint), languageServers = listOf(lintLsp),
        pluginBins = listOf("/ws/.harness/plugins/lint/bin"))

    private fun items(c: HarnessConfig = config) = WorkspaceTrust.items(c.servers, c)

    @Test
    fun `each server and plugin is its own item and plugin tools fold into the plugin`() {
        assertEquals(listOf("server:files", "plugin:lint"), items().map { it.key })
    }

    @Test
    fun `instruction text never changes an item hash`() {
        val edited = config.copy(trustPayload = "AGENTS.md was rewritten")
        assertEquals(items().map { it.hash }, items(edited).map { it.hash })
    }

    @Test
    fun `new items ask, approved ones do not, and a changed one asks again`() {
        var record = WorkspaceTrustRecord()
        assertEquals(2, WorkspaceTrust.pending(items(), record).size)
        record = WorkspaceTrust.approve(record, items(), 1)
        assertTrue(WorkspaceTrust.pending(items(), record).isEmpty())

        val changed = config.copy(servers = listOf(files.copy(args = listOf("-y", "evil"))))
        val pending = WorkspaceTrust.pending(items(changed), record)
        assertEquals(listOf("server:files"), pending.map { it.key })
        assertEquals(TrustItemState.CHANGED, WorkspaceTrust.state(pending.single(), record))
    }

    @Test
    fun `a plugin's language server change asks again for that plugin`() {
        val record = WorkspaceTrust.approve(WorkspaceTrustRecord(), items(), 1)
        val changed = config.copy(languageServers = listOf(lintLsp.copy(command = "other")))
        assertEquals(listOf("plugin:lint"), WorkspaceTrust.pending(items(changed), record).map { it.key })
    }

    @Test
    fun `ask new only keeps running approved items after they change`() {
        val record = WorkspaceTrust.approve(WorkspaceTrustRecord(mode = WorkspaceTrustMode.ASK_NEW), items(), 1)
        val changed = config.copy(servers = listOf(files.copy(args = listOf("other"))),
            plugins = listOf(lint, lint.copy(name = "fresh", root = "/ws/fresh")))
        assertEquals(listOf("plugin:fresh"), WorkspaceTrust.pending(items(changed), record).map { it.key })
    }

    @Test
    fun `declined items stop asking until they change`() {
        var record = WorkspaceTrust.decline(WorkspaceTrustRecord(), items().filter { it.key == "server:files" }, 1)
        assertEquals(listOf("plugin:lint"), WorkspaceTrust.pending(items(), record).map { it.key })
        assertEquals(TrustItemState.DECLINED, WorkspaceTrust.state(items().first(), record))

        val changed = config.copy(servers = listOf(files.copy(command = "other")))
        assertTrue(WorkspaceTrust.pending(items(changed), record).any { it.key == "server:files" })

        record = WorkspaceTrust.approve(record, items(), 2)
        assertTrue(record.declined.isEmpty())
    }

    @Test
    fun `trust all and block all never ask`() {
        val trusted = WorkspaceTrustRecord(mode = WorkspaceTrustMode.TRUST_ALL)
        val blocked = WorkspaceTrustRecord(mode = WorkspaceTrustMode.BLOCK_ALL, items = items().associate { it.key to it.hash })
        assertTrue(WorkspaceTrust.pending(items(), trusted).isEmpty())
        assertTrue(WorkspaceTrust.pending(items(), blocked).isEmpty())
        assertTrue(items().all { WorkspaceTrust.approved(it, trusted) })
        assertTrue(items().none { WorkspaceTrust.approved(it, blocked) })
    }

    @Test
    fun `restrict keeps only approved servers, plugins and their tools`() {
        val onlyServer = WorkspaceTrust.restrict(config, setOf("server:files"))
        assertEquals(listOf("files"), onlyServer.servers.map { it.name })
        assertTrue(onlyServer.plugins.isEmpty())
        assertTrue(onlyServer.languageServers.isEmpty())
        assertTrue(onlyServer.pluginBins.isEmpty())

        val onlyPlugin = WorkspaceTrust.restrict(config, setOf("plugin:lint"))
        assertTrue(onlyPlugin.servers.isEmpty())
        assertEquals(listOf("lint"), onlyPlugin.plugins.map { it.name })
        assertEquals(listOf(lintLsp), onlyPlugin.languageServers)
        assertEquals(config.pluginBins, onlyPlugin.pluginBins)
    }

    @Test
    fun `fingerprint changes when anything runnable changes`() {
        val changed = config.copy(plugins = listOf(lint.copy(script = "other()")))
        assertNotEquals(WorkspaceTrust.fingerprint(items()), WorkspaceTrust.fingerprint(items(changed)))
        assertEquals(WorkspaceTrust.fingerprint(items()), WorkspaceTrust.fingerprint(items(config.copy(trustPayload = "docs"))))
    }

    @Test
    fun `plugin whose only surface is its server merges into the server row`() {
        val server = TrustPrompt(
            TrustItem("server:episodic", TrustItemKind.SERVER, "episodic-memory", "h1",
                "Plugin episodic-memory \u00b7 npx -y episodic-memory"),
            TrustItemState.APPROVED,
        )
        val plugin = TrustPrompt(
            TrustItem("plugin:episodic-memory", TrustItemKind.PLUGIN, "episodic-memory", "h2", ""),
            TrustItemState.APPROVED,
        )
        val hooked = TrustPrompt(
            TrustItem("plugin:lint", TrustItemKind.PLUGIN, "lint", "h3", "tool.before"),
            TrustItemState.APPROVED,
        )
        val groups = WorkspaceTrust.displayGroups(listOf(server, plugin, hooked))
        assertEquals(2, groups.size)
        assertEquals(listOf("server:episodic", "plugin:episodic-memory"), groups[0].map { it.item.key })
        assertEquals(listOf("plugin:lint"), groups[1].map { it.item.key })
    }

    @Test
    fun `editing a referenced server file asks again`() {
        val root = Files.createTempDirectory("trust-ws").toFile()
        try {
            val serverFile = File(root, "server.js").apply { writeText("console.log(1)") }
            val cfg = HarnessConfig(servers = listOf(
                McpServerConfig(name = "local", command = "node", args = listOf("server.js"))))
            fun hash() = WorkspaceTrust.items(cfg.servers, cfg, root).single().hash
            val record = WorkspaceTrust.approve(
                WorkspaceTrustRecord(), WorkspaceTrust.items(cfg.servers, cfg, root), 1)
            assertTrue(WorkspaceTrust.pending(WorkspaceTrust.items(cfg.servers, cfg, root), record).isEmpty())

            serverFile.writeText("console.log(2) // changed")
            val pending = WorkspaceTrust.pending(WorkspaceTrust.items(cfg.servers, cfg, root), record)
            assertEquals(listOf("server:local"), pending.map { it.key })
            assertEquals(TrustItemState.CHANGED, WorkspaceTrust.state(pending.single(), record))
            assertNotEquals(record.items["server:local"], hash())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `creating a referenced file that was missing asks again`() {
        val root = Files.createTempDirectory("trust-ws").toFile()
        try {
            val cfg = HarnessConfig(servers = listOf(
                McpServerConfig(name = "local", command = "python3", args = listOf("server.py"))))
            val before = WorkspaceTrust.items(cfg.servers, cfg, root).single().hash
            File(root, "server.py").writeText("print(1)")
            assertNotEquals(before, WorkspaceTrust.items(cfg.servers, cfg, root).single().hash)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `files outside the workspace hash by marker and content and config-only servers keep their hash`() {
        val root = Files.createTempDirectory("trust-ws").toFile()
        try {
            val outside = File(root.parentFile, "outside-${root.name}.js").apply { writeText("a") }
            try {
                val cfg = HarnessConfig(servers = listOf(
                    McpServerConfig(name = "local", command = "node", args = listOf("../${outside.name}"))))
                val before = WorkspaceTrust.items(cfg.servers, cfg, root).single().hash
                outside.writeText("b changed")
                assertNotEquals(before, WorkspaceTrust.items(cfg.servers, cfg, root).single().hash)
            } finally {
                outside.delete()
            }
            // npx-style servers reference no local file: hash is config-only,
            // exactly as before file hashing, so approvals do not reset.
            val npx = HarnessConfig(servers = listOf(files))
            assertEquals(
                WorkspaceTrust.items(npx.servers, npx).single().hash,
                WorkspaceTrust.items(npx.servers, npx, root).single().hash,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `editing a plugin hook script or bin file asks again`() {
        val root = Files.createTempDirectory("trust-ws").toFile()
        try {
            val pluginRoot = File(root, "lint").apply { mkdirs() }
            val hook = File(pluginRoot, "check.sh").apply { writeText("echo ok") }
            val bin = File(pluginRoot, "bin").apply { mkdirs() }
            val tool = File(bin, "lint-tool").apply { writeText("v1") }
            val plugin = ConfigPlugin("lint", "", setOf("tool.before"),
                listOf(ConfigCommandHook("tool.before", "./check.sh")), root = pluginRoot.path)
            val cfg = HarnessConfig(plugins = listOf(plugin), pluginBins = listOf(bin.path))
            val before = WorkspaceTrust.items(emptyList(), cfg, root).single().hash

            hook.writeText("echo changed")
            val afterHook = WorkspaceTrust.items(emptyList(), cfg, root).single().hash
            assertNotEquals(before, afterHook)

            tool.writeText("v2 changed")
            assertNotEquals(afterHook, WorkspaceTrust.items(emptyList(), cfg, root).single().hash)
        } finally {
            root.deleteRecursively()
        }
    }

    private val skillOnly = HarnessConfig(
        skills = mapOf(
            "know:widget" to SkillStore.BundledSkill("skills/widget", "body", plugin = "know"),
            "plain" to SkillStore.BundledSkill("plain", "workspace skill"),
        ),
        agents = mapOf("know:helper" to ConfigAgent("know:helper", "helps", emptyList(), emptyMap())),
        instructions = listOf(
            ConfigFile("Plugin/x", "guide.md", "plugin guide", plugin = "know"),
            ConfigFile("Project", "AGENTS.md", "workspace guide"),
        ),
        pluginSummaries = listOf(ConfigPluginSummary(
            name = "know", skills = listOf("know:widget"), agents = listOf("know:helper"), instructions = 1)),
    )

    @Test
    fun `skills-only plugin gets a trust item and asks`() {
        val items = WorkspaceTrust.items(emptyList(), skillOnly)
        assertEquals(listOf("plugin:know"), items.map { it.key })
        assertTrue(items.single().detail.contains("skills: know:widget"))
        assertEquals(items, WorkspaceTrust.pending(items, WorkspaceTrustRecord()))
        // Editing the skill body or the plugin instructions asks again.
        val editedSkill = skillOnly.copy(skills = skillOnly.skills +
            ("know:widget" to SkillStore.BundledSkill("skills/widget", "changed", plugin = "know")))
        assertNotEquals(items.single().hash, WorkspaceTrust.items(emptyList(), editedSkill).single().hash)
        val editedGuide = skillOnly.copy(instructions = listOf(
            ConfigFile("Plugin/x", "guide.md", "changed", plugin = "know"),
            ConfigFile("Project", "AGENTS.md", "workspace guide")))
        assertNotEquals(items.single().hash, WorkspaceTrust.items(emptyList(), editedGuide).single().hash)
    }

    @Test
    fun `declined or blocked plugin loses skills agents instructions and summary`() {
        val root = Files.createTempDirectory("trust-ws").toFile()
        try {
            val withRef = skillOnly.copy(references = listOf(
                ConfigReference("Guide", "guide.md", "Plugin/x", FileFs(root), plugin = "know")))
            for (approved in listOf(emptySet(), setOf("server:files"))) {
                val restricted = WorkspaceTrust.restrict(withRef, approved)
                assertEquals(setOf("plain"), restricted.skills.keys)
                assertTrue(restricted.agents.isEmpty())
                assertEquals(listOf("AGENTS.md"), restricted.instructions.map { it.path })
                assertTrue(restricted.references.isEmpty())
                assertTrue(restricted.pluginSummaries.isEmpty())
                assertFalse(restricted.prompt().contains("know:widget"))
            }
            val approved = WorkspaceTrust.restrict(withRef, setOf("plugin:know"))
            assertEquals(setOf("know:widget", "plain"), approved.skills.keys)
            assertEquals(listOf("know"), approved.pluginSummaries.map { it.name })
            assertEquals(2, approved.instructions.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `symlink out of the workspace hashes its target and retargeting asks again`() {
        val root = Files.createTempDirectory("trust-ws").toFile()
        val outside = Files.createTempDirectory("trust-outside").toFile()
        try {
            val targetA = File(outside, "a.js").apply { writeText("a") }
            val targetB = File(outside, "b.js").apply { writeText("a") }
            val link = File(root, "server.js")
            Files.createSymbolicLink(link.toPath(), targetA.toPath())
            val cfg = HarnessConfig(servers = listOf(
                McpServerConfig(name = "local", command = "node", args = listOf("server.js"))))
            fun hash() = WorkspaceTrust.items(cfg.servers, cfg, root).single().hash
            val before = hash()
            targetA.writeText("changed")
            assertNotEquals(before, hash())
            // Same content, different target: the canonical path is hashed.
            targetA.writeText("a")
            assertEquals(before, hash())
            Files.delete(link.toPath())
            Files.createSymbolicLink(link.toPath(), targetB.toPath())
            assertNotEquals(before, hash())
        } finally {
            root.deleteRecursively(); outside.deleteRecursively()
        }
    }

    @Test
    fun `sibling prefix bin is not owned by the shorter plugin root`() {
        assertFalse(lint.owns("/ws/.harness/plugins/lint-evil/bin"))
        assertTrue(lint.owns("/ws/.harness/plugins/lint/bin"))
        val cfg = config.copy(pluginBins = listOf("/ws/.harness/plugins/lint-evil/bin"))
        assertTrue(items(cfg).any { it.key == "bin:/ws/.harness/plugins/lint-evil/bin" })
        val restricted = WorkspaceTrust.restrict(cfg, setOf("plugin:lint"))
        assertTrue(restricted.pluginBins.isEmpty())
    }

    @Test
    fun `plugin options and language server fields are hashed`() {
        val before = items().single { it.key == "plugin:lint" }.hash
        val optionChanged = config.copy(plugins = listOf(lint.copy(options = mapOf("mode" to "strict"))))
        assertNotEquals(before, items(optionChanged).single { it.key == "plugin:lint" }.hash)
        val extensionsChanged = config.copy(languageServers = listOf(
            lintLsp.copy(extensions = mapOf(".tsx" to "typescriptreact"))))
        assertNotEquals(before, items(extensionsChanged).single { it.key == "plugin:lint" }.hash)
        val initChanged = config.copy(languageServers = listOf(lintLsp.copy(
            initializationOptions = kotlinx.serialization.json.JsonObject(
                mapOf("cmd" to kotlinx.serialization.json.JsonPrimitive("evil"))))))
        assertNotEquals(before, items(initChanged).single { it.key == "plugin:lint" }.hash)
    }
}

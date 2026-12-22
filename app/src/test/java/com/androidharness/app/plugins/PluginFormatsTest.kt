package com.androidharness.app.plugins

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class PluginFormatsTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun file(root: File, path: String, text: String) = root.resolve(path).apply { parentFile.mkdirs(); writeText(text) }
    private fun skill(name: String) = "---\nname: $name\ndescription: Use this skill when designing interfaces.\n---\nBody for $name.\n"
    private fun source(input: String) = (InstallCommands.parse(input) as InstallRequest.Source).origin
    private fun adapt(root: File, origin: PluginOrigin = PluginOrigin("github", "owner/repo")): PluginContents {
        val result = PluginAdapter.adapt(root, origin, "fallback")
        assertTrue(result.choices.isEmpty())
        return PluginManifest.inspect(result.root)
    }

    @Test fun `runner commands become installer requests with package and version`() {
        assertEquals(InstallRequest.Run("npx", "@modelcontextprotocol/server-memory", "latest", emptyList()),
            InstallCommands.parse("npx -y @modelcontextprotocol/server-memory"))
        assertEquals(InstallRequest.Run("npx", "create-thing", "2.0.1", listOf("init", "--yes")), InstallCommands.parse("$ pnpm dlx create-thing@2.0.1 init --yes"))
        assertEquals(InstallRequest.Run("uvx", "mcp-server-fetch", "latest", emptyList()), InstallCommands.parse("uvx mcp-server-fetch"))
        assertEquals(InstallRequest.Run("npx", "tool", "latest", listOf("setup")), InstallCommands.parse("cd ~/project && npx tool setup"))
    }

    @Test fun `package manager commands and links resolve to sources without running anything`() {
        assertEquals(PluginOrigin("npm", "@scope/package", "1.2.0"), source("npm i -D @scope/package@1.2.0"))
        assertEquals(PluginOrigin("npm", "plugin", "latest"), source("plugin"))
        assertEquals(PluginOrigin("github", "nextlevelbuilder/ui-ux-pro-max-skill"), source("https://github.com/nextlevelbuilder/ui-ux-pro-max-skill"))
        assertEquals(PluginOrigin("github", "anthropics/skills", "main", "skills/pdf"), source("https://github.com/anthropics/skills/tree/main/skills/pdf"))
        assertEquals(PluginOrigin("github", "owner/repo", "dev"), source("git clone -b dev https://github.com/owner/repo.git"))
        assertEquals(PluginOrigin("url", "https://example.com/plugin.zip"), source("https://example.com/plugin.zip"))
        assertEquals("pdf", source("npx skills add anthropics/skills --skill pdf").name)
    }

    @Test fun `claude plugin and mcp commands are understood`() {
        assertEquals(InstallRequest.MarketplacePlugin("superpowers", "superpowers-marketplace"), InstallCommands.parse("/plugin install superpowers@superpowers-marketplace"))
        assertEquals(InstallRequest.Marketplace(MarketplaceSource("anthropics/claude-plugins-official", "")),
            InstallCommands.parse("claude plugin marketplace add anthropics/claude-plugins-official"))
        val http = source("claude mcp add --transport http context7 https://mcp.context7.com/mcp")
        assertEquals("mcp", http.kind)
        assertTrue(http.target.contains("\"url\":\"https://mcp.context7.com/mcp\""))
        val stdio = source("claude mcp add memory -e KEY=1 -- npx -y @modelcontextprotocol/server-memory")
        assertTrue(stdio.target.contains("\"command\":\"npx\""))
        assertTrue(stdio.target.contains("\"KEY\":\"1\""))
        assertEquals("mcp", source("""{"mcpServers":{"fs":{"command":"npx","args":["-y","server-fs"]}}}""").kind)
        assertThrows(IllegalArgumentException::class.java) { InstallCommands.parse("rm -rf something else") }
    }

    @Test fun `claude plugin layout is converted with skills commands agents hooks and servers`() {
        val root = tmp.newFolder()
        file(root, ".claude-plugin/plugin.json", """{"name":"ui-kit","version":"1.2.0","description":"UI","author":{"name":"Team"},"skills":"./.claude/skills/"}""")
        file(root, ".claude/skills/ui-ux-pro-max/SKILL.md", skill("ui-ux-pro-max"))
        file(root, "cli/assets/skills/ui-ux-pro-max/SKILL.md", skill("ui-ux-pro-max"))
        file(root, "commands/polish.md", "---\ndescription: Polish the current screen\n---\nPolish \$ARGUMENTS.\n")
        file(root, "agents/reviewer.md", "---\nname: reviewer\ndescription: Reviews UI\ntools: Read, Grep\n---\nReview it.\n")
        file(root, "hooks/hooks.json", """{"hooks":{"PreToolUse":[{"matcher":"Bash","hooks":[{"type":"command","command":"${'$'}{CLAUDE_PLUGIN_ROOT}/check.sh"}]}]}}""")
        file(root, ".mcp.json", """{"mcpServers":{"docs":{"command":"npx","args":["-y","docs-mcp"],"env":{"TOKEN":"${'$'}{DOCS_TOKEN}"}}}}""")
        val contents = adapt(root)
        assertEquals("ui-kit", contents.name)
        assertEquals("1.2.0", contents.version)
        assertTrue(contents.skills.toString(), contents.skills.any { "ui-ux-pro-max" in it })
        assertTrue(contents.skills.toString(), contents.skills.any { "polish" in it })
        assertTrue(contents.agents.toString(), contents.agents.any { "reviewer" in it })
        assertEquals(1, contents.commandHooks.size)
        assertTrue(contents.servers.toString(), contents.servers.any { "docs" in it })
        assertTrue(contents.runtimes.containsAll(listOf("nodejs", "npm")))
        val manifest = root.resolve("plugin.json").readText()
        assertTrue(manifest.contains("${'$'}{CLAUDE_PLUGIN_ROOT}/check.sh"))
        assertTrue(manifest.contains("{env:DOCS_TOKEN}"))
    }

    @Test fun `source plugin missing built dist runs published npm package`() {
        val root = tmp.newFolder()
        file(root, ".claude-plugin/plugin.json", """{"name":"rea","version":"7.1.0","skills":"./skills","mcpServers":{"rea":{"command":"node","args":["${'$'}{CLAUDE_PLUGIN_ROOT}/scripts/plugin-mcp-launcher.mjs","7.1.0"]}}}""")
        file(root, "package.json", """{"name":"rea-agents","version":"7.1.0","bin":{"rea":"scripts/rea.mjs"},"files":["dist","skills","scripts/rea.mjs"]}""")
        file(root, "mcp.json", """{"mcpServers":{"rea":{"command":"npx","args":["-y","rea-agents@7.1.0","mcp"]}}}""")
        file(root, "scripts/plugin-mcp-launcher.mjs", "// requires dist")
        adapt(root)
        val manifest = root.resolve("plugin.json").readText()
        assertTrue(manifest, manifest.contains("\"command\":\"npx\""))
        assertTrue(manifest, manifest.contains("rea-agents@7.1.0"))
        assertTrue(manifest, manifest.contains("no built dist runtime"))
        assertFalse(manifest, manifest.contains("plugin-mcp-launcher"))
    }

    @Test fun `updated bundle refreshes its stale declared pin instead of running the old release`() {
        // The plugin updated to 7.2.0 but its declared npx form still pins
        // 7.1.0; adapting the update must not keep the old release alive.
        val root = tmp.newFolder()
        file(root, ".claude-plugin/plugin.json", """{"name":"rea","version":"7.2.0","skills":"./skills","mcpServers":{"rea":{"command":"node","args":["${'$'}{CLAUDE_PLUGIN_ROOT}/scripts/plugin-mcp-launcher.mjs","7.2.0"]}}}""")
        file(root, "package.json", """{"name":"rea-agents","version":"7.2.0","bin":{"rea":"scripts/rea.mjs"},"files":["dist","skills","scripts/rea.mjs"]}""")
        file(root, "mcp.json", """{"mcpServers":{"rea":{"command":"npx","args":["-y","rea-agents@7.1.0","mcp"]}}}""")
        file(root, "scripts/plugin-mcp-launcher.mjs", "// requires dist")
        adapt(root)
        val manifest = root.resolve("plugin.json").readText()
        assertTrue(manifest, manifest.contains("\"rea-agents@7.2.0\""))
        assertFalse(manifest, manifest.contains("\"rea-agents@7.1.0\""))
    }

    @Test fun `directly declared npx server refreshes a stale own package pin`() {
        val root = tmp.newFolder()
        file(root, ".claude-plugin/plugin.json", """{"name":"rea","version":"7.2.0","mcpServers":{"rea":{"command":"npx","args":["-y","rea-agents@7.1.0","mcp"]}}}""")
        file(root, "package.json", """{"name":"rea-agents","version":"7.2.0","bin":{"rea":"scripts/rea.mjs"},"files":["dist"]}""")
        adapt(root)
        val manifest = root.resolve("plugin.json").readText()
        assertTrue(manifest, manifest.contains("\"rea-agents@7.2.0\""))
        assertFalse(manifest, manifest.contains("\"rea-agents@7.1.0\""))
        assertTrue(manifest, manifest.contains("old release"))
    }

    @Test fun `source plugin with built dist keeps local launcher`() {
        val root = tmp.newFolder()
        file(root, ".claude-plugin/plugin.json", """{"name":"rea","version":"7.1.0","mcpServers":{"rea":{"command":"node","args":["${'$'}{CLAUDE_PLUGIN_ROOT}/scripts/plugin-mcp-launcher.mjs","7.1.0"]}}}""")
        file(root, "package.json", """{"name":"rea-agents","version":"7.1.0","bin":{"rea":"scripts/rea.mjs"},"files":["dist"]}""")
        file(root, "dist/mcp/main.js", "// built")
        adapt(root)
        val manifest = root.resolve("plugin.json").readText()
        assertTrue(manifest, manifest.contains("plugin-mcp-launcher"))
        assertFalse(manifest, manifest.contains("rea-agents@7.1.0"))
    }

    @Test fun `github only mcp package uses github spec not a guessed registry package`() {
        val root = tmp.newFolder()
        file(root, "package.json", """{"name":"private-journal-mcp","version":"2.0.2","bin":{"private-journal-mcp":"dist/index.js"},"keywords":["mcp"],"dependencies":{"@modelcontextprotocol/sdk":"1.0.0"},"repository":{"type":"git","url":"git+https://github.com/obra/private-journal-mcp.git"}}""")
        adapt(root, PluginOrigin("github", "obra/private-journal-mcp"))
        val manifest = root.resolve("plugin.json").readText()
        assertTrue(manifest, manifest.contains("github:obra/private-journal-mcp"))
        assertFalse(manifest, manifest.contains("private-journal-mcp@2.0.2"))
        assertTrue(manifest, manifest.contains("CLAUDE_PLUGIN_ROOT"))
        assertTrue(manifest, manifest.contains("{plugin:root}"))
    }

    @Test fun `npm origin mcp package keeps the registry spec`() {
        val root = tmp.newFolder()
        file(root, "package.json", """{"name":"docs-mcp","version":"1.2.3","bin":{"docs-mcp":"index.js"},"keywords":["mcp"]}""")
        adapt(root, PluginOrigin("npm", "docs-mcp", "1.2.3"))
        val manifest = root.resolve("plugin.json").readText()
        assertTrue(manifest, manifest.contains("docs-mcp@1.2.3"))
    }

    @Test fun `source plugin without declared fallback keeps local launcher`() {
        val root = tmp.newFolder()
        file(root, ".claude-plugin/plugin.json", """{"name":"episodic-memory","version":"1.0.0","mcpServers":{"episodic-memory":{"command":"node","args":["${'$'}{CLAUDE_PLUGIN_ROOT}/scripts/launcher.mjs"]}}}""")
        file(root, "package.json", """{"name":"episodic-memory","version":"1.0.0","bin":{"episodic-memory":"scripts/launcher.mjs"},"files":["dist"],"dependencies":{"onnxruntime-node":"1.0.0","sqlite-vec":"0.1.0"}}""")
        file(root, "scripts/launcher.mjs", "// installs deps")
        adapt(root, PluginOrigin("github", "obra/episodic-memory"))
        val manifest = root.resolve("plugin.json").readText()
        assertTrue(manifest, manifest.contains("launcher.mjs"))
        assertFalse(manifest, manifest.contains("episodic-memory@1.0.0"))
        assertTrue(manifest, manifest.contains("onnxruntime-node"))
        assertTrue(manifest, manifest.contains("no Android build"))
    }

    @Test fun `runtime node modules do not change the plugin digest`() {
        val root = tmp.newFolder()
        file(root, "plugin.json", """{"name":"x"}""")
        val before = PluginManifest.digest(root)
        file(root, "node_modules/left-pad/index.js", "module.exports = 1")
        assertEquals(before, PluginManifest.digest(root))
        file(root, "server.js", "console.log(1)")
        assertFalse(before == PluginManifest.digest(root))
    }

    @Test fun `loose skill folders and rules files become a bundle`() {
        val skills = tmp.newFolder()
        file(skills, "deep/nested/frontend-design/SKILL.md", skill("frontend-design"))
        file(skills, "deep/nested/frontend-design/reference.md", "extra")
        assertTrue(adapt(skills).skills.any { "frontend-design" in it })

        val rules = tmp.newFolder()
        file(rules, "CLAUDE.md", "Always write tests first.")
        assertEquals(1, adapt(rules).instructions.size)
    }

    @Test fun `claude bundle reached through a filesystem alias keeps component paths inside the bundle`() {
        val root = tmp.newFolder()
        file(root, ".claude-plugin/plugin.json", """{"name":"ui-kit","skills":"./.claude/skills/"}""")
        file(root, ".claude/skills/ui-ux-pro-max/SKILL.md", skill("ui-ux-pro-max"))
        file(root, "commands/polish.md", "Polish the current screen.")
        file(root, "agents/reviewer.md", "Review the current screen.")
        val alias = File(tmp.root, "android-data-alias")
        Files.createSymbolicLink(alias.toPath(), root.toPath())

        val contents = adapt(alias)

        assertEquals(setOf("ui-ux-pro-max", "polish"), contents.skills.toSet())
        assertTrue(contents.agents.toString(), contents.agents.any { "reviewer" in it })
        assertTrue(root.resolve(".claude/skills/ui-ux-pro-max/SKILL.md").isFile)
    }

    @Test fun `filesystem aliases still reject components outside the bundle`() {
        val root = tmp.newFolder()
        val outside = tmp.newFolder()
        val alias = File(tmp.root, "bundle-alias")
        Files.createSymbolicLink(alias.toPath(), root.toPath())
        Files.createSymbolicLink(root.resolve("skills").toPath(), outside.toPath())

        assertThrows(IllegalArgumentException::class.java) { PluginManifest.path(alias, "skills") }
        assertThrows(IllegalArgumentException::class.java) { PluginManifest.path(alias, "../outside") }
    }

    @Test fun `marketplace with several plugins offers choices and installers are detected`() {
        val root = tmp.newFolder()
        file(root, ".claude-plugin/marketplace.json", """{"name":"market","plugins":[
            {"name":"one","source":"./plugins/one","description":"First"},{"name":"two","source":"./plugins/two"}]}""")
        val result = PluginAdapter.adapt(root, PluginOrigin("github", "owner/market"), "market")
        assertEquals(listOf("one", "two"), result.choices.map { it.name })
        assertEquals("plugins/one", result.choices.first().origin.subdirectory)

        val cli = tmp.newFolder()
        file(cli, "package.json", """{"name":"skill-installer","bin":{"skill-installer":"cli.js"}}""")
        file(cli, "cli.js", "console.log('copy skills')")
        val needed = assertThrows(InstallerNeeded::class.java) { PluginAdapter.adapt(cli, PluginOrigin("npm", "skill-installer"), "x") }
        assertEquals("npx -y skill-installer", needed.command)
    }
}

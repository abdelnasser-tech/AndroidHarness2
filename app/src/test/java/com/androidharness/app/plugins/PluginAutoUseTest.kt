package com.androidharness.app.plugins

import com.androidharness.app.config.HarnessConfigLoader
import com.androidharness.app.skills.SkillStore
import com.androidharness.app.tools.SkillsListTool
import com.androidharness.app.tools.ToolContext
import com.androidharness.app.workspace.FileFs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Plugin auto-use: an enabled plugin is surfaced to the model with its
 * reachable components and a relevance-gated use-unprompted contract, a
 * disabled plugin is surfaced nowhere, and a broken enabled plugin is
 * named as failed instead of silently absent.
 */
class PluginAutoUseTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun file(root: File, path: String, text: String) =
        root.resolve(path).apply { parentFile.mkdirs(); writeText(text) }
    private fun skill(name: String) =
        "---\nname: $name\ndescription: Use $name when testing.\ncategory: test\n---\nBody for $name.\n"

    private fun workspace(): File {
        val root = tmp.newFolder()
        file(root, "harness.json",
            """{"plugins":{"paths":[".harness/plugins"],"disable":["offplug"]}}""")
        // Bin-only plugin: no skill, instruction or agent to surface it.
        file(root, ".harness/plugins/binonly/plugin.json",
            """{"name":"binonly","version":"2.1","description":"Formats widget files","bin":["bin"]}""")
        file(root, ".harness/plugins/binonly/bin/widget-fmt", "#!/usr/bin/env bash\necho fmt\n")
        // Skills-only plugin.
        file(root, ".harness/plugins/skillonly/plugin.json",
            """{"name":"skillonly","version":"1","description":"Widget know-how","skills":["skills"]}""")
        file(root, ".harness/plugins/skillonly/skills/widget/SKILL.md", skill("widget"))
        // Disabled plugin with a skill that must never surface.
        file(root, ".harness/plugins/offplug/plugin.json",
            """{"name":"offplug","version":"1","description":"Must stay hidden","skills":["skills"]}""")
        file(root, ".harness/plugins/offplug/skills/secret/SKILL.md", skill("secret"))
        // Enabled but broken.
        file(root, ".harness/plugins/broken/plugin.json",
            """{"name":"broken","version":"1","instructions":["missing.md"]}""")
        return root
    }

    @Test fun `enabled plugins are surfaced with components and relevance contract`() {
        val config = HarnessConfigLoader().load(FileFs(workspace()))
        val prompt = config.prompt()
        assertTrue(prompt.contains("# Plugins"))
        assertTrue(prompt.contains("use it unprompted"))
        assertTrue(prompt.contains("never force a plugin onto unrelated work"))
        assertTrue(prompt.contains("- binonly 2.1 — Formats widget files [shell commands: widget-fmt]"))
        assertTrue(prompt.contains("- skillonly 1 — Widget know-how [skills: skillonly:widget]"))
        assertEquals(listOf("binonly", "skillonly"), config.pluginSummaries.map { it.name })
        assertEquals(listOf("widget-fmt"), config.pluginSummaries.first().commands)
    }

    @Test fun `disabled plugin is surfaced nowhere`() {
        val config = HarnessConfigLoader().load(FileFs(workspace()))
        val prompt = config.prompt()
        assertFalse(prompt.contains("offplug"))
        assertFalse(prompt.contains("Must stay hidden"))
        assertFalse(config.skills.keys.any { it.contains("secret") })
        val catalog = SkillStore(emptyMap(), tmp.newFolder(), { null }, { emptySet() })
            .configured(config).catalog()
        assertTrue(catalog.contains("skillonly:widget"))
        assertFalse(catalog.contains("secret"))
    }

    @Test fun `broken enabled plugin is named as failed not absent`() {
        val config = HarnessConfigLoader().load(FileFs(workspace()))
        val prompt = config.prompt()
        assertTrue(prompt.contains("# Plugins that failed to load"))
        assertTrue(prompt.contains("- broken:"))
        assertFalse(config.pluginSummaries.any { it.name == "broken" })
    }

    @Test fun `managed disabled plugin does not reach the prompt`() {
        val bundle = tmp.newFolder()
        file(bundle, "plugin.json",
            """{"name":"managed","version":"3","description":"Managed widget tools","skills":["skills"]}""")
        file(bundle, "skills/widget/SKILL.md", skill("widget"))
        val store = PluginStore(tmp.newFolder())
        val record = store.install(PluginManagerTestSupport.prepared(bundle), "global", "Global")

        val enabled = HarnessConfigLoader(managedPlugins = store.configurationSources("project:x"))
            .load(FileFs(tmp.newFolder()))
        assertTrue(enabled.prompt().contains("- managed 3 — Managed widget tools"))

        store.setEnabled(record.id, false)
        val disabled = HarnessConfigLoader(managedPlugins = store.configurationSources("project:x"))
            .load(FileFs(tmp.newFolder()))
        assertFalse(disabled.prompt().contains("managed"))
        assertTrue(disabled.pluginSummaries.isEmpty())
        assertTrue(disabled.skills.isEmpty())
    }

    @Test fun `project override off hides a global plugin for that project only`() {
        val bundle = tmp.newFolder()
        file(bundle, "plugin.json",
            """{"name":"managed","version":"3","description":"Managed widget tools","skills":["skills"]}""")
        file(bundle, "skills/widget/SKILL.md", skill("widget"))
        val store = PluginStore(tmp.newFolder())
        val record = store.install(PluginManagerTestSupport.prepared(bundle), "global", "Global")
        store.setEnabledFor(record.id, "project:x", false)

        val here = HarnessConfigLoader(managedPlugins = store.configurationSources("project:x"))
            .load(FileFs(tmp.newFolder()))
        assertFalse(here.prompt().contains("managed"))
        val elsewhere = HarnessConfigLoader(managedPlugins = store.configurationSources("project:y"))
            .load(FileFs(tmp.newFolder()))
        assertTrue(elsewhere.prompt().contains("- managed 3"))
    }

    @Test fun `settings disabled skill is named nowhere as available`() {
        // Exact flagged case: the plugin is enabled, its only skill is
        // switched off in Settings → Skills. The catalog already dropped
        // it; the plugin summary must not keep promising it.
        val config = HarnessConfigLoader().load(FileFs(workspace()))
        val hidden = config.hidingDisabledSkills(setOf("skillonly:widget"))
        val prompt = hidden.prompt()
        assertFalse(prompt.contains("skillonly"))
        assertFalse(prompt.contains("skills:"))
        assertTrue(prompt.contains("- binonly 2.1"))
        assertEquals(listOf("binonly"), hidden.pluginSummaries.map { it.name })
        // No toggle, no churn: identical config, identical prompt bytes.
        assertSame(config, config.hidingDisabledSkills(emptySet()))
        assertEquals(config.prompt(), config.hidingDisabledSkills(setOf("unrelated")).prompt())
    }

    @Test fun `plugin with other components stays without its disabled skill`() {
        val root = tmp.newFolder()
        file(root, "harness.json", """{"plugins":{"paths":[".harness/plugins"]}}""")
        file(root, ".harness/plugins/mixed/plugin.json",
            """{"name":"mixed","version":"1","description":"Mixed bag","skills":["skills"],"bin":["bin"],""" +
                """"mcp":{"live":{"url":"https://example.com"},"dead":{"url":"https://example.com","enabled":false}}}""")
        file(root, ".harness/plugins/mixed/skills/widget/SKILL.md", skill("widget"))
        file(root, ".harness/plugins/mixed/bin/mixed-fmt", "#!/usr/bin/env bash\necho fmt\n")
        val config = HarnessConfigLoader().load(FileFs(root))
        // A manifest-disabled MCP server is never named as available.
        assertEquals(listOf("live"), config.pluginSummaries.single().servers)
        assertFalse(config.prompt().contains("dead"))
        val hidden = config.hidingDisabledSkills(setOf("mixed:widget"))
        val prompt = hidden.prompt()
        assertTrue(prompt.contains("- mixed 1 — Mixed bag"))
        assertTrue(prompt.contains("shell commands: mixed-fmt"))
        assertTrue(prompt.contains("MCP servers: live"))
        assertFalse(prompt.contains("widget"))
        assertEquals(emptyList<String>(), hidden.pluginSummaries.single().skills)
    }

    @Test fun `skills list names no disabled skill`() = runBlocking {
        val store = SkillStore(
            bundled = mapOf(
                "git" to SkillStore.BundledSkill("git", skill("git")),
                "sketch" to SkillStore.BundledSkill("sketch", skill("sketch")),
            ),
            userDir = tmp.newFolder(), projectDir = { null }, disabled = { setOf("git") },
        )
        val result = SkillsListTool(store).execute(JsonObject(emptyMap()), ToolContext(FileFs(tmp.newFolder())))
        assertTrue(result.output.contains("sketch"))
        assertFalse(result.output.contains("git"))
    }
}

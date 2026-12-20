package com.androidharness.app.skills

import com.androidharness.app.data.MassImportMode
import com.androidharness.app.data.MassTransfer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class SkillGroupsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun skill(name: String, body: String = "Body of $name."): String = """
        ---
        name: $name
        description: Trigger line for $name that tells the model when to load it.
        category: test
        ---

        $body
    """.trimIndent()

    private fun writeSkill(root: File, rel: String, body: String = "Body."): File {
        val dir = File(root, rel).apply { mkdirs() }
        File(dir, "SKILL.md").writeText(skill(dir.name, body))
        return dir
    }

    private fun store(user: File, project: File? = null): SkillStore =
        SkillStore(emptyMap(), user, { project }, { emptySet() })

    @Test fun `nested grouped skills are discovered and load by name with support files`() {
        val user = tmp.newFolder("user")
        val dir = writeSkill(user, "medical/usmle/step-one", "Grouped body.")
        File(dir, "references").mkdirs()
        File(dir, "references/notes.md").writeText("Reference text")
        writeSkill(user, "plain", "Plain body.")
        val s = store(user)
        val listed = s.list().associateBy { it.name }
        assertEquals("medical/usmle", listed.getValue("step-one").group)
        assertEquals("", listed.getValue("plain").group)
        assertTrue(s.view("step-one").getOrThrow().content.contains("Grouped body."))
        assertTrue(s.view("step-one", "references/notes.md").getOrThrow().content.contains("Reference text"))
        assertEquals(listOf("medical", "medical/usmle"), s.userGroups())
        // Frozen catalog sees the same skills, grouped by category as before.
        val frozen = store(user).freeze()
        assertEquals(setOf("step-one", "plain"), frozen.list().map { it.name }.toSet())
        assertTrue(frozen.view("step-one").isSuccess)
    }

    @Test fun `move to group and back keeps the whole folder`() {
        val user = tmp.newFolder("user")
        val dir = writeSkill(user, "alpha", "Alpha body.")
        File(dir, "scripts").mkdirs()
        File(dir, "scripts/run.sh").writeText("echo hi")
        writeSkill(user, "beta", "Beta body.")
        val s = store(user)
        assertTrue(s.createGroup("medical").isSuccess)
        assertEquals(2, s.moveUserSkills(listOf("alpha", "beta"), "medical").getOrThrow())
        assertTrue(File(user, "medical/alpha/scripts/run.sh").isFile)
        assertEquals("medical", s.list().first { it.name == "alpha" }.group)
        assertTrue(s.view("alpha", "scripts/run.sh").getOrThrow().content.contains("echo hi"))
        assertEquals(1, s.moveUserSkills(listOf("alpha"), "").getOrThrow())
        assertTrue(File(user, "alpha/SKILL.md").isFile)
        assertEquals("", s.list().first { it.name == "alpha" }.group)
    }

    @Test fun `rename and delete group never delete skills`() {
        val user = tmp.newFolder("user")
        writeSkill(user, "medical/alpha", "Alpha body.")
        writeSkill(user, "medical/usmle/beta", "Beta body.")
        val s = store(user)
        assertEquals("clinical", s.renameGroup("medical", "clinical").getOrThrow())
        assertTrue(File(user, "clinical/usmle/beta/SKILL.md").isFile)
        assertEquals(2, s.deleteGroup("clinical").getOrThrow())
        assertFalse(File(user, "clinical").exists())
        assertTrue(File(user, "alpha/SKILL.md").isFile)
        assertTrue(File(user, "usmle/beta/SKILL.md").isFile)
        assertEquals(setOf("alpha", "beta"), s.list().map { it.name }.toSet())
    }

    @Test fun `delete group conflict aborts before any move`() {
        val user = tmp.newFolder("user")
        writeSkill(user, "alpha", "Ungrouped alpha.")
        writeSkill(user, "medical/alpha", "Grouped alpha.")
        writeSkill(user, "medical/beta", "Beta body.")
        val s = store(user)
        assertTrue(s.deleteGroup("medical").isFailure)
        assertTrue(File(user, "medical/beta/SKILL.md").isFile)
        assertTrue(File(user, "medical/alpha/SKILL.md").isFile)
    }

    @Test fun `duplicate names resolve deterministically and stay visible`() {
        val user = tmp.newFolder("user")
        writeSkill(user, "zeta/alpha", "Zeta alpha.")
        writeSkill(user, "beta/alpha", "Beta alpha.")
        val s = store(user)
        // No Ungrouped copy: alphabetically first group path wins.
        assertTrue(s.view("alpha").getOrThrow().content.contains("Beta alpha."))
        assertEquals(1, s.list().first { it.name == "alpha" }.duplicateCount)
        // An Ungrouped copy beats every grouped copy.
        writeSkill(user, "alpha", "Ungrouped alpha.")
        assertTrue(s.view("alpha").getOrThrow().content.contains("Ungrouped alpha."))
        assertEquals(2, s.list().first { it.name == "alpha" }.duplicateCount)
        // Moving a duplicated name is refused instead of guessing.
        assertTrue(s.moveUserSkills(listOf("alpha"), "medical").isFailure)
        // Deleting removes every copy so none resurfaces.
        assertTrue(s.deleteUser("alpha"))
        assertTrue(s.list().none { it.name == "alpha" })
    }

    @Test fun `move conflict preflight leaves every skill in place`() {
        val user = tmp.newFolder("user")
        writeSkill(user, "alpha", "Alpha body.")
        writeSkill(user, "beta", "Beta body.")
        // A stray folder with beta's name blocks the target group.
        File(user, "medical/beta").mkdirs()
        val s = store(user)
        assertTrue(s.moveUserSkills(listOf("alpha", "beta"), "medical").isFailure)
        assertTrue(File(user, "alpha/SKILL.md").isFile)
        assertTrue(File(user, "beta/SKILL.md").isFile)
        assertFalse(File(user, "medical/alpha").exists())
    }

    @Test fun `editing a grouped skill keeps its group`() {
        val user = tmp.newFolder("user")
        writeSkill(user, "medical/alpha", "Old body.")
        val s = store(user)
        s.saveUser(skill("alpha", "New body."))
        assertTrue(File(user, "medical/alpha/SKILL.md").readText().contains("New body."))
        assertFalse(File(user, "alpha").exists())
        val patched = s.patchUserOrCopy("alpha", "New body.", "Patched body.")
        assertTrue(patched.isSuccess)
        assertTrue(File(user, "medical/alpha/SKILL.md").readText().contains("Patched body."))
    }

    @Test fun `grouping does not change the catalog prompt`() {
        val user = tmp.newFolder("user")
        writeSkill(user, "alpha", "Alpha body.")
        writeSkill(user, "beta", "Beta body.")
        val before = store(user).freeze().catalog()
        val s = store(user)
        assertTrue(s.moveUserSkills(listOf("alpha", "beta"), "medical").isSuccess)
        val after = store(user).freeze().catalog()
        assertEquals(before, after)
        assertEquals(after, store(user).freeze().catalog())
    }

    @Test fun `export and import preserve group and old bundles import ungrouped`() {
        val user = tmp.newFolder("user")
        val dir = writeSkill(user, "medical/usmle/alpha", "Alpha body.")
        File(dir, "templates").mkdirs()
        File(dir, "templates/card.md").writeText("Card")
        writeSkill(user, "beta", "Beta body.")
        val bundle = MassTransfer.exportSkills(store(user).exportEntries())
        assertTrue(bundle.contains("medical/usmle"))

        val restored = tmp.newFolder("restored")
        val target = store(restored)
        val (entries, invalid) = MassTransfer.parseSkills(bundle)
        assertEquals(0, invalid)
        target.importEntries(entries, MassImportMode.MERGE)
        assertTrue(File(restored, "medical/usmle/alpha/templates/card.md").isFile)
        assertEquals("medical/usmle", target.list().first { it.name == "alpha" }.group)
        assertEquals("", target.list().first { it.name == "beta" }.group)

        // A bundle from before grouping has no group field at all.
        val old = MassTransfer.exportSkills(listOf(
            MassTransfer.SkillEntry("gamma", content = skill("gamma", "Gamma body."))))
            .lines().filterNot { it.contains("\"group\"") }.joinToString("\n").replace(Regex(",\\s*\\}"), "}")
        val (oldEntries, oldInvalid) = MassTransfer.parseSkills(old)
        assertEquals(0, oldInvalid)
        target.importEntries(oldEntries, MassImportMode.MERGE)
        assertTrue(File(restored, "gamma/SKILL.md").isFile)
        assertEquals("", target.list().first { it.name == "gamma" }.group)

        // An unsafe group path is rejected, never written outside the layer.
        val evil = MassTransfer.exportSkills(listOf(
            MassTransfer.SkillEntry("delta", content = skill("delta"), group = "../escape")))
        val (evilEntries, evilInvalid) = MassTransfer.parseSkills(evil)
        assertEquals(0, evilEntries.size)
        assertEquals(1, evilInvalid)
    }

    @Test fun `project grouped skills display their group and win over user`() {
        val user = tmp.newFolder("user")
        val project = tmp.newFolder("project")
        writeSkill(user, "alpha", "User alpha.")
        writeSkill(project, "medical/alpha", "Project alpha.")
        val s = store(user, project)
        val meta = s.list().first { it.name == "alpha" }
        assertEquals(SkillSource.PROJECT, meta.source)
        assertEquals("medical", meta.group)
        assertTrue(s.view("alpha").getOrThrow().content.contains("Project alpha."))
    }

    @Test fun `category symlink views do not duplicate canonical skills`() {
        val user = tmp.newFolder("user")
        val alpha = writeSkill(user, "alpha", "Canonical alpha.")
        writeSkill(user, "beta", "Canonical beta.")
        val category = File(user, "_categories/medical").apply { mkdirs() }
        val alphaView = File(category, "alpha")
        val betaView = File(category, "beta")
        Files.createSymbolicLink(alphaView.toPath(), alpha.toPath())
        Files.createSymbolicLink(betaView.toPath(), File(user, "beta").toPath())
        // A copied skill under an underscore view container is also ignored.
        writeSkill(user, "_categories/copied/gamma", "View gamma.")
        // A direct symlinked skill directory outside _categories is ignored too.
        Files.createSymbolicLink(File(user, "alpha-link").toPath(), alpha.toPath())

        val s = store(user)
        val listed = s.list().associateBy { it.name }
        assertEquals(setOf("alpha", "beta"), listed.keys)
        assertEquals(0, listed.getValue("alpha").duplicateCount)
        assertEquals("", listed.getValue("alpha").group)
        assertTrue(s.view("alpha").getOrThrow().content.contains("Canonical alpha."))
        assertEquals(emptyList<String>(), s.userGroups())
        assertTrue(Files.isSymbolicLink(alphaView.toPath()))
        assertTrue(Files.isSymbolicLink(betaView.toPath()))
        assertTrue(File(user, "alpha/SKILL.md").isFile)
    }

    @Test fun `workspace and bundled display groups use category with folder precedence`() {
        fun meta(name: String, source: SkillSource, category: String, group: String = "", enabled: Boolean = true) =
            SkillMeta(name, "desc", category, source, name, enabled, group = group)
        val workspace = skillDisplayGroups(listOf(
            meta("alpha", SkillSource.PROJECT, "medical"),
            meta("beta", SkillSource.PROJECT, "medical", enabled = false),
            meta("gamma", SkillSource.PROJECT, "coding", group = "folder-group"),
            meta("delta", SkillSource.PROJECT, "general"),
        ))
        assertEquals(listOf("", "folder-group", "medical"), workspace.map { it.label })
        val medical = workspace.first { it.label == "medical" }
        assertEquals(1, medical.enabledCount)
        assertEquals(2, medical.totalCount)
        assertFalse(medical.isFolderGroup)
        assertTrue(workspace.first { it.label == "folder-group" }.isFolderGroup)
        assertEquals(listOf("delta"), workspace.first { it.label.isEmpty() }.members.map { it.name })

        val bundled = skillDisplayGroups(listOf(
            meta("one", SkillSource.BUNDLED, "repo"),
            meta("two", SkillSource.BUNDLED, "repo"),
            meta("three", SkillSource.BUNDLED, "writing"),
        ))
        assertEquals(listOf("repo", "writing"), bundled.map { it.label })
        assertEquals(listOf(2, 1), bundled.map { it.totalCount })
    }

    @Test fun `invalid group names are rejected`() {
        val user = tmp.newFolder("user")
        val s = store(user)
        assertTrue(s.createGroup("../escape").isFailure)
        assertTrue(s.createGroup(".hidden").isFailure)
        assertTrue(s.createGroup("a/b/c").isFailure)
        assertTrue(s.createGroup("Medical USMLE").isSuccess)
        assertEquals(listOf("Medical USMLE"), s.userGroups())
    }

    @Test fun `workspace skill delete moves to trash and cleans category link and empty group`() {
        val user = tmp.newFolder("user")
        val project = tmp.newFolder("project")
        val dir = writeSkill(project, "engineering/openrouter-kilo", "Workspace body.")
        File(dir, "references").mkdirs()
        File(dir, "references/notes.md").writeText("Keep me")
        val category = File(project, "_categories/web").apply { mkdirs() }
        val link = File(category, "openrouter-kilo")
        Files.createSymbolicLink(link.toPath(), File("../../engineering/openrouter-kilo").toPath())
        val s = store(user, project)
        assertEquals(SkillSource.PROJECT, s.list().first { it.name == "openrouter-kilo" }.source)

        val result = s.deleteSkills(listOf("openrouter-kilo"))

        assertEquals(listOf("openrouter-kilo"), result.deletedNames)
        assertEquals(emptyList<String>(), result.refusedNames)
        assertEquals(1, result.backupPaths.size)
        assertTrue(File(result.backupPaths.single(), "SKILL.md").isFile)
        assertTrue(File(result.backupPaths.single(), "references/notes.md").isFile)
        assertFalse(File(project, "engineering").exists())
        assertFalse(Files.isSymbolicLink(link.toPath()))
        assertFalse(s.list().any { it.name == "openrouter-kilo" })
        assertFalse(s.catalog().contains("openrouter-kilo"))
    }

    @Test fun `bundled skill delete and move are refused`() {
        val user = tmp.newFolder("user")
        val bundled = mapOf("git" to SkillStore.BundledSkill("git", skill("git")))
        val s = SkillStore(bundled, user, { null }, { emptySet() })

        val result = s.deleteSkills(listOf("git"))

        assertEquals(emptyList<String>(), result.deletedNames)
        assertEquals(listOf("git"), result.refusedNames)
        assertTrue(s.list().any { it.name == "git" && it.source == SkillSource.BUNDLED })
        assertTrue(s.moveSelectedSkills(listOf("git"), "engineering").isFailure)
    }

    @Test fun `workspace skill moves within workspace groups`() {
        val user = tmp.newFolder("user")
        val project = tmp.newFolder("project")
        writeSkill(project, "openrouter-kilo", "Workspace body.")
        val s = store(user, project)

        assertEquals(1, s.moveSelectedSkills(listOf("openrouter-kilo"), "engineering").getOrThrow())
        assertTrue(File(project, "engineering/openrouter-kilo/SKILL.md").isFile)
        assertEquals("engineering", s.list().first { it.name == "openrouter-kilo" }.group)
        assertEquals(listOf("engineering"), s.workspaceGroups())
    }
}

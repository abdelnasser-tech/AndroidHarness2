package com.androidharness.app.skills

import java.io.File
import java.nio.file.Files

/**
 * Three-layer skill tree. Project wins, then user, then bundled.
 * Disabled names stay on disk but drop out of the catalog and slash picker.
 */
class SkillStore(
    private val bundled: Map<String, BundledSkill>,
    private val userDir: File,
    private val projectDir: () -> File?,
    private val disabled: () -> Set<String>,
    private val optionalBundled: () -> Map<String, BundledSkill> = { emptyMap() },
    private val configuredSkills: Map<String, BundledSkill> = emptyMap(),
    private val configuration: com.androidharness.app.config.HarnessConfig? = null,
    /** The selected workspace folder, used for ${CLAUDE_PROJECT_DIR} in third-party skills. */
    private val workspaceRoot: File? = null,
) {
    private var frozen: List<Located>? = null
    // Disabled set captured at freeze: a mid-run settings write or a late
    // collector emission must not change catalog/key between rounds.
    private var frozenDisabled: Set<String>? = null
    private fun disabledNow(): Set<String> = frozenDisabled ?: disabled()
    fun freeze(): SkillStore {
        if (frozen != null) return this
        frozenDisabled = disabled()
        // Single pass over every layer. The previous list().flatMap { findAll }
        // rescanned and re-read every skill directory once per listed skill,
        // quadratic disk IO on the pre-dispatch path of every run. The
        // key/name filters preserve the old frozen set exactly: a skill only
        // froze when its map key or folder name matched its parsed name.
        val out = mutableListOf<Located>()
        (bundled + optionalBundled()).forEach { (key, b) ->
            parseLocated(b.content, SkillSource.BUNDLED, b.relativeDir, b.files)
                ?.takeIf { it.meta.name == key }?.let(out::add)
        }
        scanDirFiles(userDir).forEach { (name, content, files, rel) ->
            parseLocated(content, SkillSource.USER, rel, files, home = File(userDir, rel), group = groupOf(rel))
                ?.takeIf { it.meta.name == name }?.let(out::add)
        }
        projectDir()?.let { dir ->
            scanDirFiles(dir).forEach { (name, content, files, rel) ->
                parseLocated(content, SkillSource.PROJECT, rel, files, home = File(dir, rel), group = groupOf(rel))
                    ?.takeIf { it.meta.name == name }?.let(out::add)
            }
        }
        configuredSkills.forEach { (key, b) ->
            parseLocated(b.content, SkillSource.PROJECT, b.relativeDir, b.files, b.directory, pluginRoot = b.pluginRoot, listedName = b.name)
                ?.takeIf { it.meta.name == key }?.let(out::add)
        }
        frozen = out
        return this
    }
    /** A fixed project directory keeps one chat's catalog independent of the selected workspace. */
    fun forProject(directory: File?): SkillStore = SkillStore(bundled, userDir, { directory }, disabled, optionalBundled)
    fun configured(config: com.androidharness.app.config.HarnessConfig): SkillStore =
        if (!config.present) this else SkillStore(bundled, userDir, { null }, disabled, optionalBundled, config.skills, config, workspaceRoot)

    fun forWorkspace(workspace: com.androidharness.app.workspace.WorkspaceFs): SkillStore {
        if (configuration != null) return this
        val primary = (workspace as? com.androidharness.app.workspace.ChatWorkspaceFs)?.primary?.fs ?: workspace
        val root = primary.shellRoot
        return SkillStore(bundled, userDir, { root?.resolve(".harness/skills") }, disabled, optionalBundled, workspaceRoot = root)
    }

    /**
     * [directory] is the skill's real folder when it has one; its files are then listed and read on demand.
     * [pluginRoot] is the installed plugin the skill came from, for ${CLAUDE_PLUGIN_ROOT}.
     */
    data class BundledSkill(
        val relativeDir: String,
        val content: String,
        val files: Map<String, String> = emptyMap(),
        val directory: String? = null,
        val pluginRoot: String? = null,
        /** The name the skill is listed and loaded by when it differs from its own, such as plugin:skill. */
        val name: String? = null,
        /** The plugin that contributed this skill, for workspace-trust restriction; null for workspace/app skills. */
        val plugin: String? = null,
    )

    fun list(): List<SkillMeta> {
        val off = disabledNow()
        fun finish(meta: SkillMeta, duplicates: Int) = meta.copy(
            enabled = meta.name !in off && configuration?.skillEnabled(meta.name) != false,
            duplicateCount = duplicates,
        )
        frozen?.let { entries ->
            return entries.groupBy { it.meta.name }.values.mapNotNull { matches ->
                val winner = pickWinner(matches) ?: return@mapNotNull null
                finish(winner.meta, matches.count { it.meta.source == winner.meta.source } - 1)
            }.sortedWith(compareBy({ it.category }, { it.name }))
        }
        val all = mutableListOf<SkillMeta>()
        all += scanBundled()
        all += scanDir(userDir, SkillSource.USER)
        projectDir()?.let { all += scanDir(it, SkillSource.PROJECT) }
        all += configuredSkills.values.mapNotNull {
            parseLocated(it.content, SkillSource.PROJECT, it.relativeDir, it.files, it.directory, pluginRoot = it.pluginRoot, listedName = it.name)?.meta
        }
        return all.groupBy { it.name }.values.map { matches ->
            val winner = matches.minWithOrNull(metaOrder)!!
            finish(winner, matches.count { it.source == winner.source } - 1)
        }.sortedWith(compareBy({ it.category }, { it.name }))
    }

    /** Layer first (project, user, bundled), then Ungrouped before grouped, then path. Never filesystem order. */
    private val metaOrder = compareBy<SkillMeta>(
        { layerRank(it.source) },
        { it.relativeDir.count { c -> c == '/' } },
        { it.relativeDir },
    )

    private fun layerRank(source: SkillSource): Int = when (source) {
        SkillSource.PROJECT -> 0
        SkillSource.USER -> 1
        SkillSource.BUNDLED -> 2
    }

    fun enabled(): List<SkillMeta> = list().filter { it.enabled }

    fun catalog(): String {
        val enabled = enabled().filter { it.modelInvocable }
        if (enabled.isEmpty()) return ""
        val grouped = enabled.groupBy { it.category }
        val index = buildString {
            for (category in grouped.keys.sorted()) {
                append("  ").append(category).append(":\n")
                for (skill in grouped.getValue(category).sortedBy { it.name }) {
                    append("    - ").append(skill.name).append(": ").append(skill.description).append('\n')
                }
            }
        }
        return buildSkillsPromptBlock(index)
    }

    /** Every listed name, plus the plain name of a plugin skill when no other skill uses it. */
    fun slashNames(): Set<String> {
        val names = enabled().filter { it.userInvocable }.map { it.name }
        val plain = names.filter { ':' in it }.groupBy { it.substringAfter(':') }.filter { (short, all) -> all.size == 1 && short !in names }.keys
        return (names + plain).toSet()
    }

    private var folderMemo: List<File>? = null

    /**
     * Real folders of the enabled skills that were picked for each name, plus the installed plugin each came from.
     * The shell sandbox lets commands read and run what is inside them, so a skill's bundled scripts work from
     * where they are installed. Remembered once the catalog is frozen, because every shell call asks.
     */
    fun folders(): List<File> {
        folderMemo?.let { return it }
        val found = linkedSetOf<File>()
        enabled().forEach { meta ->
            val located = pickWinner(findAll(meta.name)) ?: return@forEach
            located.skillFolder?.takeIf { it.isDirectory }?.let(found::add)
            located.pluginRoot?.let(::File)?.takeIf { it.isDirectory }?.let(found::add)
        }
        return found.toList().also { if (frozen != null) folderMemo = it }
    }

    /**
     * The listed name for [name]. Plugin skills are listed as plugin:skill; their plain name still works when only one
     * enabled skill has it, as in Claude Code.
     */
    fun resolve(name: String): String {
        val key = name.trim().removePrefix("/")
        if (key.isEmpty() || ':' in key || findAll(key).isNotEmpty()) return key
        return enabled().map { it.name }.filter { it.substringAfter(':') == key && ':' in it }.singleOrNull() ?: key
    }

    fun view(name: String, filePath: String? = null): Result<SkillView> {
        val key = resolve(name)
        if (key.isEmpty()) return Result.failure(SkillParseException("Missing skill name."))
        if (".." in key) return Result.failure(SkillParseException("Path traversal is not allowed."))

        if (key in disabledNow() || configuration?.skillEnabled(key) == false) {
            return Result.failure(
                SkillParseException("Skill '$key' is disabled. Enable it in Settings → Skills."),
            )
        }

        val matches = findAll(key)
        if (matches.isEmpty()) {
            val available = enabled().joinToString(", ") { it.name }
            return Result.failure(
                SkillParseException("Skill '$key' not found." + if (available.isNotEmpty()) " Available: $available" else ""),
            )
        }
        val winner = pickWinner(matches)
            ?: return Result.failure(
                SkillParseException(
                    "Ambiguous skill name '$key': ${matches.size} matches. Load one by a unique name.",
                ),
            )

        if (!filePath.isNullOrBlank()) {
            val extra = readSupportFile(winner, filePath)
                ?: return Result.failure(
                    SkillParseException(
                        "File '$filePath' not found in skill '$key'. " +
                            "Use a path from the skill's supporting files list.",
                    ),
                )
            return Result.success(
                SkillView(
                    name = winner.meta.name,
                    description = winner.meta.description,
                    category = winner.meta.category,
                    content = expand(extra, winner),
                    source = winner.meta.source,
                    linkedFiles = winner.linkedFiles,
                ),
            )
        }

        val header = winner.directory?.let { folder ->
            "Skill folder: ${folder.path}\nScripts, data and other files named in this skill are in that folder. " +
                "Run its scripts from there, even where the text below shows another path such as .claude/skills/${winner.meta.name}/.\n\n"
        }.orEmpty()
        return Result.success(
            SkillView(
                name = winner.meta.name,
                description = winner.meta.description,
                category = winner.meta.category,
                content = header + commandNote(winner.content) + SkillHostNotes.forBody(winner.content) + expand(winner.content, winner),
                source = winner.meta.source,
                linkedFiles = winner.linkedFiles,
            ),
        )
    }

    /**
     * Cheap identity of what view(name, filePath) would return: winning
     * layer, folder, file stamp when file-backed, and a content hash.
     * Lets the engine skip reloading an unchanged skill in one session.
     */
    fun viewFingerprint(name: String, filePath: String? = null): String? {
        val key = resolve(name)
        if (key.isEmpty() || ".." in key) return null
        if (key in disabledNow() || configuration?.skillEnabled(key) == false) return null
        val winner = pickWinner(findAll(key)) ?: return null
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        fun feed(text: String) { digest.update(text.toByteArray(Charsets.UTF_8)); digest.update(0) }
        feed(winner.meta.source.name); feed(winner.meta.relativeDir)
        if (!filePath.isNullOrBlank()) {
            val cleaned = filePath.trim().replace('\\', '/').trimStart('/')
            if (".." in cleaned) return null
            val file = winner.directory?.resolve(cleaned)
            if (file != null && file.isFile) {
                feed(file.canonicalPath); feed(file.length().toString()); feed(file.lastModified().toString())
            } else {
                val extra = readSupportFile(winner, filePath) ?: return null
                feed(cleaned); feed(extra)
            }
        } else {
            winner.directory?.let { folder ->
                val main = folder.resolve("SKILL.md")
                feed(folder.canonicalPath)
                if (main.isFile) { feed(main.length().toString()); feed(main.lastModified().toString()) }
                feed(winner.linkedFiles.joinToString(","))
            }
            feed(winner.content)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** When the model loads a command itself, nobody filled in its placeholders, so it is told what they mean. */
    private fun commandNote(content: String): String {
        val parsed = runCatching { SkillParser.parse(content) }.getOrNull() ?: return ""
        if (!CommandTemplate.applies(parsed.fields, parsed.body)) return ""
        return "This skill is a slash command. \$ARGUMENTS and {{args}} stand for the input of the task at hand, and \$1, \$2 for its words. " +
            "A !`command` or !{command} is a shell command whose output belongs in its place: run it first. @path or @{path} names a file to read.\n\n"
    }

    /** A skill run as a slash command: its frontmatter and its body with plugin and project paths filled in. */
    data class Command(val name: String, val fields: Map<String, String>, val body: String, val folder: File?)

    /** The skill behind /[name] when it is a command or takes arguments; null for an ordinary skill. */
    fun command(name: String): Command? {
        val key = resolve(name)
        if (key in disabledNow() || configuration?.skillEnabled(key) == false) return null
        val winner = pickWinner(findAll(key)) ?: return null
        val parsed = runCatching { SkillParser.parse(winner.content) }.getOrNull() ?: return null
        if (!CommandTemplate.applies(parsed.fields, parsed.body)) return null
        return Command(winner.meta.name, parsed.fields, expand(parsed.body, winner), winner.directory ?: winner.pluginRoot?.let(::File))
    }

    /** The SKILL.md text that wins for [name], enabled or not, for showing and editing; null when missing or ambiguous. */
    fun document(name: String): SkillDocument? {
        val key = resolve(name)
        val winner = pickWinner(findAll(key)) ?: return null
        return SkillDocument(winner.meta.copy(enabled = key !in disabledNow() && configuration?.skillEnabled(key) != false),
            winner.content, winner.linkedFiles, winner.directory?.path)
    }

    fun saveUser(content: String): ParsedSkill {
        val parsed = SkillParser.validateUserContent(content)
        // Editing a grouped skill writes back into its group folder; a new
        // skill starts Ungrouped. Grouping is never lost by an edit.
        val dir = userSkillFolder(parsed.name) ?: File(userDir, parsed.name)
        dir.mkdirs()
        File(dir, "SKILL.md").writeText(parsed.raw)
        frozen = null
        folderMemo = null
        return parsed
    }

    /** The winning user-layer folder for [name], grouped or not; null when the user layer has no such skill. */
    fun userSkillFolder(name: String): File? =
        scanDirFiles(userDir).filter { it.first == name }
            .minWithOrNull(compareBy({ it.fourth.count { c -> c == '/' } }, { it.fourth }))
            ?.let { File(userDir, it.fourth) }

    /** Every group folder in the user layer, including empty ones, sorted. */
    fun userGroups(): List<String> = groupsIn(userDir)

    /** Every real group folder in the workspace layer, excluding category symlink views. */
    fun workspaceGroups(): List<String> = projectDir()?.let(::groupsIn).orEmpty()

    private fun groupsIn(root: File): List<String> {
        if (!root.isDirectory) return emptyList()
        val groups = sortedSetOf<String>()
        fun walk(dir: File, prefix: String, depth: Int) {
            dir.listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") }
                .sortedBy { it.name }.forEach { child ->
                    // Category views such as _categories/<category>/<name>
                    // are organization links, not real groups. Never list,
                    // move, rename, or delete through them.
                    if (Files.isSymbolicLink(child.toPath())) return@forEach
                    if (child.name.startsWith("_") && !File(child, "SKILL.md").isFile) return@forEach
                    if (File(child, "SKILL.md").isFile) return@forEach
                    val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                    // A folder counts as a group when it is empty (just
                    // created) or holds skills or subgroups.
                    val kids = child.listFiles().orEmpty()
                    if (kids.isEmpty() || kids.any { it.isDirectory }) groups += rel
                    if (depth < MAX_GROUP_DEPTH) walk(child, rel, depth + 1)
                }
        }
        walk(root, "", 1)
        return groups.toList()
    }

    /** Validates and normalizes a group path; null when it is not a safe group name. Empty means Ungrouped. */
    fun normalizeGroup(raw: String): String? {
        val cleaned = raw.trim().replace('\\', '/').trim('/')
        if (cleaned.isEmpty()) return ""
        val segments = cleaned.split('/').map { it.trim() }
        if (segments.size > MAX_GROUP_DEPTH) return null
        if (segments.any { !GROUP_SEGMENT.matches(it) }) return null
        return segments.joinToString("/")
    }

    fun createGroup(raw: String): Result<String> {
        val group = normalizeGroup(raw)?.takeIf { it.isNotEmpty() }
            ?: return Result.failure(SkillParseException("Use 1 to $MAX_GROUP_DEPTH group names of letters, numbers, spaces, - or _."))
        val dir = File(userDir, group)
        if (File(dir, "SKILL.md").isFile) return Result.failure(SkillParseException("A skill already uses the folder '$group'."))
        if (dir.exists() && !dir.isDirectory) return Result.failure(SkillParseException("A file already uses the name '$group'."))
        if (!dir.exists() && !dir.mkdirs()) return Result.failure(SkillParseException("Could not create group '$group'."))
        return Result.success(group)
    }

    fun renameGroup(oldRaw: String, newRaw: String): Result<String> {
        val old = normalizeGroup(oldRaw)?.takeIf { it.isNotEmpty() }
            ?: return Result.failure(SkillParseException("That group cannot be renamed."))
        val new = normalizeGroup(newRaw)?.takeIf { it.isNotEmpty() }
            ?: return Result.failure(SkillParseException("Use 1 to $MAX_GROUP_DEPTH group names of letters, numbers, spaces, - or _."))
        if (old == new) return Result.success(new)
        val from = File(userDir, old)
        val to = File(userDir, new)
        if (!from.isDirectory || File(from, "SKILL.md").isFile) {
            return Result.failure(SkillParseException("Group '$old' was not found."))
        }
        if (new.startsWith("$old/")) return Result.failure(SkillParseException("A group cannot move inside itself."))
        if (to.exists()) return Result.failure(SkillParseException("'$new' already exists. Nothing was moved."))
        to.parentFile?.mkdirs()
        if (!from.renameTo(to)) return Result.failure(SkillParseException("Could not rename group '$old'. Nothing was moved."))
        frozen = null
        folderMemo = null
        return Result.success(new)
    }

    /**
     * Deletes a group folder only. Its skills move to Ungrouped and its
     * subgroups move to the top level; skills are never deleted. Any name
     * conflict aborts before the first move, and a failed move rolls back.
     */
    fun deleteGroup(raw: String): Result<Int> {
        val group = normalizeGroup(raw)?.takeIf { it.isNotEmpty() }
            ?: return Result.failure(SkillParseException("That group cannot be deleted."))
        val dir = File(userDir, group)
        if (!dir.isDirectory || File(dir, "SKILL.md").isFile) {
            return Result.failure(SkillParseException("Group '$group' was not found."))
        }
        val children = dir.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }
        val conflicts = children.filter { File(userDir, it.name).exists() }.map { it.name }
        if (conflicts.isNotEmpty()) {
            return Result.failure(SkillParseException(
                "Cannot ungroup '$group': ${conflicts.joinToString(", ")} already exists in Ungrouped. Nothing was moved."))
        }
        val moved = mutableListOf<Pair<File, File>>()
        for (child in children) {
            val dest = File(userDir, child.name)
            if (!child.renameTo(dest)) {
                moved.asReversed().forEach { (from, to) -> to.renameTo(from) }
                return Result.failure(SkillParseException("Could not move '${child.name}' out of '$group'. Rolled back."))
            }
            moved += child to dest
        }
        // Only stray files can remain; keep them by refusing rather than deleting data.
        if (dir.listFiles().orEmpty().isNotEmpty()) {
            moved.asReversed().forEach { (from, to) -> to.renameTo(from) }
            return Result.failure(SkillParseException("Group '$group' still holds files that are not skills. Nothing was moved."))
        }
        dir.delete()
        frozen = null
        folderMemo = null
        return Result.success(moved.size)
    }

    /**
     * Moves file-backed user or workspace skills into [groupRaw] inside
     * their own layer. Bundled and plugin/configured skills are refused.
     * Preflight checks every conflict before the first move; a failure
     * rolls already-moved skills back. Returns the moved count.
     */
    fun moveUserSkills(names: Collection<String>, groupRaw: String): Result<Int> =
        planMove(names, groupRaw, userDir, "your skills").mapCatching(::executeMove)

    fun moveWorkspaceSkills(names: Collection<String>, groupRaw: String): Result<Int> {
        val dir = projectDir() ?: return Result.failure(SkillParseException("No workspace skills folder is available. Nothing was moved."))
        return planMove(names, groupRaw, dir, "workspace skills").mapCatching(::executeMove)
    }

    fun moveSelectedSkills(names: Collection<String>, groupRaw: String): Result<Int> {
        val byName = list().associateBy { it.name }
        val userNames = mutableListOf<String>()
        val workspaceNames = mutableListOf<String>()
        for (name in names.distinct()) {
            when (byName[name]?.source) {
                SkillSource.USER -> userNames += name
                SkillSource.PROJECT -> workspaceNames += name
                SkillSource.BUNDLED -> return Result.failure(SkillParseException(
                    "'$name' is bundled with the app, so it cannot be moved. Nothing was moved."))
                null -> return Result.failure(SkillParseException("'$name' was not found. Nothing was moved."))
            }
        }
        val plans = mutableListOf<Pair<File, File>>()
        if (userNames.isNotEmpty()) {
            val plan = planMove(userNames, groupRaw, userDir, "your skills")
            if (plan.isFailure) return Result.failure(plan.exceptionOrNull()!!)
            plans += plan.getOrThrow()
        }
        if (workspaceNames.isNotEmpty()) {
            val dir = projectDir() ?: return Result.failure(SkillParseException(
                "Workspace skills from plugins or configuration cannot be moved here. Nothing was moved."))
            val plan = planMove(workspaceNames, groupRaw, dir, "workspace skills")
            if (plan.isFailure) return Result.failure(plan.exceptionOrNull()!!)
            plans += plan.getOrThrow()
        }
        return runCatching { executeMove(plans) }
    }

    private fun planMove(
        names: Collection<String>,
        groupRaw: String,
        root: File,
        layerLabel: String,
    ): Result<List<Pair<File, File>>> {
        val group = normalizeGroup(groupRaw)
            ?: return Result.failure(SkillParseException("Use 1 to $MAX_GROUP_DEPTH group names of letters, numbers, spaces, - or _."))
        val targetDir = if (group.isEmpty()) root else File(root, group)
        if (File(targetDir, "SKILL.md").isFile) {
            return Result.failure(SkillParseException("A skill already uses the folder '$group'. Nothing was moved."))
        }
        val scanned = scanDirFiles(root)
        val plan = mutableListOf<Pair<File, File>>()
        for (name in names.distinct()) {
            val copies = scanned.filter { it.first == name }
            if (copies.isEmpty()) {
                return Result.failure(SkillParseException("'$name' is not in $layerLabel, so it cannot be moved. Nothing was moved."))
            }
            if (copies.size > 1) {
                return Result.failure(SkillParseException(
                    "'$name' exists ${copies.size} times in $layerLabel (${copies.joinToString(", ") { it.fourth }}). Resolve the duplicate first. Nothing was moved."))
            }
            val from = File(root, copies[0].fourth)
            val to = File(targetDir, from.name)
            if (from.canonicalPath == to.canonicalPath) continue
            if (to.exists() || Files.isSymbolicLink(to.toPath())) {
                return Result.failure(SkillParseException("'${from.name}' already exists in ${group.ifEmpty { "Ungrouped" }}. Nothing was moved."))
            }
            plan += from to to
        }
        return Result.success(plan)
    }

    private fun executeMove(plan: List<Pair<File, File>>): Int {
        if (plan.isEmpty()) return 0
        plan.forEach { (_, to) -> to.parentFile?.mkdirs() }
        val moved = mutableListOf<Pair<File, File>>()
        for ((from, to) in plan) {
            if (!from.renameTo(to)) {
                moved.asReversed().forEach { (f, t) -> t.renameTo(f) }
                throw SkillParseException("Could not move '${from.name}'. Rolled back, nothing was moved.")
            }
            moved += from to to
        }
        frozen = null
        folderMemo = null
        return moved.size
    }

    /** Names of skills stored in the user layer, the only layer mass import writes. */
    fun userSkillNames(): Set<String> = scanDirFiles(userDir).map { it.first }.toSet()

    /**
     * Exportable form of the winning skill for each name (all listed when
     * [names] is null), including text support files. Secret-looking file
     * names and binary files are excluded; see MassTransfer.
     */
    fun exportEntries(names: Collection<String>? = null): List<com.androidharness.app.data.MassTransfer.SkillEntry> {
        val wanted = names?.toSet() ?: list().map { it.name }.toSet()
        return list().filter { it.name in wanted }.mapNotNull { meta ->
            val winner = pickWinner(findAll(meta.name)) ?: return@mapNotNull null
            val files = linkedMapOf<String, String>()
            winner.support.forEach { (path, text) ->
                if (!com.androidharness.app.data.MassTransfer.isSecretPath(path) && '\u0000' !in text) files[path] = text
            }
            winner.directory?.let { folder ->
                for (dir in SUPPORT_DIRS) {
                    val sub = File(folder, dir)
                    if (!sub.isDirectory) continue
                    sub.walkTopDown().filter { it.isFile && it.length() <= 512_000 }.take(300).forEach { f ->
                        val rel = "$dir/${f.relativeTo(sub).invariantSeparatorsPath}"
                        if (rel in files || com.androidharness.app.data.MassTransfer.isSecretPath(rel)) return@forEach
                        val text = runCatching { f.readText() }.getOrNull() ?: return@forEach
                        if ('\u0000' !in text) files[rel] = text
                    }
                }
            }
            com.androidharness.app.data.MassTransfer.SkillEntry(
                name = meta.name, source = meta.source.name, enabled = meta.enabled,
                content = winner.content, files = files, group = meta.group,
            )
        }
    }

    /**
     * Mass import into the user layer. The whole user skills folder is copied
     * to a timestamped sibling backup first; each skill is written to a temp
     * folder and renamed into place, so a failure never leaves a half skill.
     * REPLACE clears only user skills; bundled and workspace skills stay.
     */
    fun importEntries(
        entries: List<com.androidharness.app.data.MassTransfer.SkillEntry>,
        mode: com.androidharness.app.data.MassImportMode,
    ): com.androidharness.app.data.MassResult {
        userDir.mkdirs()
        var backupPath = ""
        if (userDir.listFiles().orEmpty().isNotEmpty()) {
            val stamp = java.time.Instant.now().toString().replace(Regex("[^0-9]"), "").take(17)
            var backup = File(userDir.parentFile, userDir.name + "-backup-" + stamp)
            var suffix = 1
            while (backup.exists()) {
                backup = File(userDir.parentFile, userDir.name + "-backup-" + stamp + "-" + suffix++)
            }
            userDir.copyRecursively(backup, overwrite = false)
            backupPath = backup.absolutePath
        }
        val existing = userSkillNames()
        if (mode == com.androidharness.app.data.MassImportMode.REPLACE) {
            userDir.listFiles().orEmpty().forEach { it.deleteRecursively() }
        }
        var imported = 0
        var skipped = 0
        entries.forEach { entry ->
            if (mode == com.androidharness.app.data.MassImportMode.SKIP_DUPLICATES && entry.name in existing) {
                skipped++; return@forEach
            }
            val tmp = File(userDir, ".import-" + entry.name)
            tmp.deleteRecursively()
            tmp.mkdirs()
            try {
                File(tmp, "SKILL.md").writeText(entry.content)
                entry.files.forEach { (path, text) ->
                    val target = File(tmp, path)
                    target.parentFile?.mkdirs()
                    target.writeText(text)
                }
                // Group assignment round-trips; old bundles without a group
                // land Ungrouped. An unsafe group name also lands Ungrouped
                // rather than writing outside the user layer.
                val group = normalizeGroup(entry.group).orEmpty()
                val destDir = if (group.isEmpty()) userDir else File(userDir, group)
                check(!File(destDir, "SKILL.md").isFile) { "Group folder '$group' is a skill folder" }
                destDir.mkdirs()
                // Replace every same-name copy in the user layer so an import
                // never leaves a shadowed duplicate behind.
                scanDirFiles(userDir).filter { it.first == entry.name }
                    .forEach { File(userDir, it.fourth).deleteRecursively() }
                val dest = File(destDir, entry.name)
                dest.deleteRecursively()
                check(tmp.renameTo(dest)) { "Could not install skill ${entry.name}" }
                imported++
            } finally {
                tmp.deleteRecursively()
            }
        }
        frozen = null
        folderMemo = null
        return com.androidharness.app.data.MassResult(imported, skipped, backupPath)
    }

    /** Deletes every user-layer copy of [name], grouped or not, so no shadowed duplicate resurfaces. */
    fun deleteUser(name: String): Boolean {
        val copies = scanDirFiles(userDir).filter { it.first == name }
        if (copies.isEmpty()) {
            val dir = File(userDir, name)
            return dir.exists() && File(dir, "SKILL.md").isFile && dir.deleteRecursively()
        }
        var ok = true
        copies.forEach { if (!File(userDir, it.fourth).deleteRecursively()) ok = false }
        frozen = null
        folderMemo = null
        return ok
    }

    data class SkillDeleteResult(
        val deletedNames: List<String>,
        val backupPaths: List<String>,
        val refusedNames: List<String>,
    )

    /**
     * Safely deletes selected file-backed user or workspace skills by moving
     * every copy in the winning layer to a timestamped .trash folder inside
     * that layer. Bundled skills and plugin/configuration skills with no
     * workspace folder are refused. Category symlink views pointing at a
     * deleted workspace skill are removed, and empty group folders are
     * cleaned up. The next catalog build omits deleted skills.
     */
    fun deleteSkills(names: Collection<String>): SkillDeleteResult {
        val byName = list().associateBy { it.name }
        val deleted = mutableListOf<String>()
        val backups = mutableListOf<String>()
        val refused = mutableListOf<String>()
        val stamp = java.time.Instant.now().toString().replace(Regex("[^0-9]"), "").take(17)
        for (name in names.distinct()) {
            val meta = byName[name]
            val root = when (meta?.source) {
                SkillSource.USER -> userDir
                SkillSource.PROJECT -> projectDir()
                SkillSource.BUNDLED, null -> null
            }
            val copies = root?.let { scanDirFiles(it).filter { copy -> copy.first == name } }.orEmpty()
            if (root == null || copies.isEmpty()) {
                refused += name
                continue
            }
            var movedAll = true
            val movedBackups = mutableListOf<String>()
            for (copy in copies) {
                val from = File(root, copy.fourth)
                var dest = File(root, ".trash/$stamp/${copy.fourth}")
                var suffix = 1
                while (dest.exists() || Files.isSymbolicLink(dest.toPath())) {
                    dest = File(root, ".trash/$stamp/${copy.fourth}-$suffix")
                    suffix++
                }
                dest.parentFile?.mkdirs()
                val moved = from.renameTo(dest) || runCatching {
                    from.copyRecursively(dest, overwrite = false)
                    from.deleteRecursively()
                }.getOrDefault(false)
                if (!moved) {
                    movedAll = false
                    break
                }
                movedBackups += dest.absolutePath
                cleanupCategoryLinks(root, name, copy.fourth)
                cleanupEmptyParents(root, from.parentFile)
            }
            if (movedAll) {
                deleted += name
                backups += movedBackups
            } else {
                refused += name
                backups += movedBackups
            }
        }
        if (deleted.isNotEmpty()) {
            frozen = null
            folderMemo = null
        }
        return SkillDeleteResult(deleted, backups, refused)
    }

    private fun cleanupCategoryLinks(root: File, name: String, relativeDir: String) {
        val views = File(root, "_categories")
        if (!views.isDirectory) return
        views.walkTopDown().forEach { entry ->
            if (!Files.isSymbolicLink(entry.toPath())) return@forEach
            val target = runCatching {
                val raw = Files.readSymbolicLink(entry.toPath())
                if (raw.isAbsolute) raw.toFile() else File(entry.parentFile, raw.toString())
            }.getOrNull()
            val targetRel = target?.let {
                runCatching { it.canonicalFile.relativeTo(root.canonicalFile).invariantSeparatorsPath }.getOrNull()
            }
            if (entry.name == name || targetRel == relativeDir) {
                runCatching { Files.deleteIfExists(entry.toPath()) }
            }
        }
        cleanupEmptyParents(root, views)
    }

    private fun cleanupEmptyParents(root: File, start: File?) {
        var current = start
        while (current != null && current.canonicalPath != root.canonicalPath &&
            current.canonicalPath.startsWith(root.canonicalPath + File.separator)
        ) {
            if (current.listFiles().orEmpty().isNotEmpty()) break
            val parent = current.parentFile
            if (!current.delete()) break
            current = parent
        }
    }

    /** Deletes one folder inside the user layer by relative path; storage cleanup uses it for skills and groups. */
    fun deleteUserFolder(relativeDir: String): Boolean {
        val cleaned = relativeDir.trim().replace('\\', '/').trim('/')
        if (cleaned.isEmpty() || cleaned.split('/').any { it.isBlank() || it == "." || it == ".." }) return false
        val dir = File(userDir, cleaned)
        if (!dir.canonicalPath.startsWith(userDir.canonicalPath + File.separator)) return false
        if (!dir.exists()) return false
        val ok = dir.deleteRecursively()
        frozen = null
        folderMemo = null
        return ok
    }

    fun patchUserOrCopy(name: String, oldString: String, newString: String): Result<String> {
        if (oldString == newString) {
            return Result.failure(SkillParseException("old_string and new_string are identical."))
        }
        val located = findAll(name).let { pickWinner(it) }
            ?: return Result.failure(SkillParseException("Skill '$name' not found."))
        val current = located.content
        val count = countOccurrences(current, oldString)
        if (count == 0) return Result.failure(SkillParseException("old_string was not found in $name."))
        if (count > 1) {
            return Result.failure(
                SkillParseException("old_string appears $count times in $name; make it more specific."),
            )
        }
        val next = current.replaceFirst(oldString, newString)
        val parsed = runCatching { SkillParser.validateUserContent(next) }
            .getOrElse { return Result.failure(it) }
        val dir = userSkillFolder(parsed.name) ?: File(userDir, parsed.name)
        dir.mkdirs()
        File(dir, "SKILL.md").writeText(parsed.raw)
        return Result.success("Patched ${parsed.name} (saved to your skills).")
    }

    /** [skillFolder] is where the skill's files really live, even when they are held in memory; [pluginRoot] is its plugin. */
    private data class Located(
        val meta: SkillMeta,
        val content: String,
        val linkedFiles: List<String>,
        val support: Map<String, String>,
        val directory: File? = null,
        val skillFolder: File? = directory,
        val pluginRoot: String? = null,
    )

    private fun expand(text: String, located: Located): String =
        SkillVariables.expand(text, located.skillFolder?.path, located.pluginRoot, workspaceRoot?.path)

    private fun findAll(name: String): List<Located> {
        frozen?.let { return it.filter { located -> located.meta.name == name } }
        val out = mutableListOf<Located>()
        (bundled + optionalBundled())[name]?.let { b ->
            parseLocated(b.content, SkillSource.BUNDLED, b.relativeDir, b.files)?.let { out += it }
        }
        scanDirFiles(userDir).filter { it.first == name }.forEach { (_, content, files, rel) ->
            parseLocated(content, SkillSource.USER, rel, files, home = File(userDir, rel), group = groupOf(rel))?.let { out += it }
        }
        projectDir()?.let { dir ->
            scanDirFiles(dir).filter { it.first == name }.forEach { (_, content, files, rel) ->
                parseLocated(content, SkillSource.PROJECT, rel, files, home = File(dir, rel), group = groupOf(rel))?.let { out += it }
            }
        }
        configuredSkills[name]?.let { b ->
            parseLocated(b.content, SkillSource.PROJECT, b.relativeDir, b.files, b.directory, pluginRoot = b.pluginRoot, listedName = b.name)?.let { out += it }
        }
        return out
    }

    /**
     * Deterministic winner: project layer, then user, then bundled. Inside
     * one layer an Ungrouped skill beats a grouped one, then the group path
     * decides alphabetically. Duplicates stay visible through
     * [SkillMeta.duplicateCount] instead of breaking the skill outright.
     */
    private fun pickWinner(matches: List<Located>): Located? =
        matches.minWithOrNull(compareBy({ layerRank(it.meta.source) },
            { it.meta.relativeDir.count { c -> c == '/' } }, { it.meta.relativeDir }))

    private fun parseLocated(
        content: String,
        source: SkillSource,
        relativeDir: String,
        files: Map<String, String>,
        directory: String? = null,
        home: File? = null,
        pluginRoot: String? = null,
        listedName: String? = null,
        group: String = "",
    ): Located? {
        val parsed = runCatching { SkillParser.parse(content) }.getOrNull() ?: return null
        val folder = directory?.let(::File)?.takeIf { it.isDirectory }
        val meta = SkillMeta(
            name = listedName ?: parsed.name,
            // Plugin skills are chosen by their description, as in Claude Code, so it is listed in full.
            description = if (pluginRoot != null || listedName != null) parsed.description.replace(Regex("\\s+"), " ").take(MAX_PLUGIN_DESCRIPTION)
                else parsed.catalogDescription,
            category = parsed.category,
            source = source,
            relativeDir = relativeDir,
            enabled = true,
            modelInvocable = parsed.fields["disable-model-invocation"]?.trim()?.lowercase() != "true",
            userInvocable = parsed.fields["user-invocable"]?.trim()?.lowercase() != "false",
            group = group,
        )
        if (folder != null) {
            val listed = folder.walkTopDown().onEnter { it == folder || !it.name.startsWith(".") && it.name !in setOf("node_modules", "__pycache__") }
                .filter { it.isFile && it.name != "SKILL.md" }.take(MAX_LISTED + 1)
                .map { it.relativeTo(folder).invariantSeparatorsPath }.sorted().toList()
            return Located(meta, parsed.raw, listed.take(MAX_LISTED), files, folder, folder, pluginRoot)
        }
        return Located(meta, parsed.raw, files.keys.sorted(), files, null, home, pluginRoot)
    }

    private fun scanBundled(): List<SkillMeta> =
        (bundled + optionalBundled()).values.mapNotNull { b ->
            val parsed = runCatching { SkillParser.parse(b.content) }.getOrNull() ?: return@mapNotNull null
            SkillMeta(
                name = parsed.name,
                description = parsed.catalogDescription,
                category = parsed.category,
                source = SkillSource.BUNDLED,
                relativeDir = b.relativeDir,
                enabled = true,
                modelInvocable = parsed.fields["disable-model-invocation"]?.trim()?.lowercase() != "true",
                userInvocable = parsed.fields["user-invocable"]?.trim()?.lowercase() != "false",
            )
        }

    private fun scanDir(dir: File, source: SkillSource): List<SkillMeta> =
        scanDirFiles(dir).mapNotNull { (name, content, _, rel) ->
            val parsed = runCatching { SkillParser.parse(content) }.getOrNull() ?: return@mapNotNull null
            SkillMeta(
                name = parsed.name.ifBlank { name },
                description = parsed.catalogDescription,
                category = parsed.category,
                source = source,
                relativeDir = rel,
                enabled = true,
                modelInvocable = parsed.fields["disable-model-invocation"]?.trim()?.lowercase() != "true",
                userInvocable = parsed.fields["user-invocable"]?.trim()?.lowercase() != "false",
                group = groupOf(rel),
            )
        }

    /**
     * Discovers skills at the top level (Ungrouped) and inside group
     * folders up to [MAX_GROUP_DEPTH] levels deep. A folder with SKILL.md
     * is a skill and is never descended into, so support folders stay
     * support folders. Dot folders (import staging, backups) are skipped
     * and symlinked folders are not followed, so grouping needs no links
     * and cannot loop. Order is sorted by relative path, never filesystem
     * order, which keeps the frozen catalog deterministic.
     */
    private fun scanDirFiles(dir: File): List<Quad> {
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val out = mutableListOf<Quad>()
        fun walk(current: File, prefix: String, groupDepth: Int) {
            current.listFiles().orEmpty()
                .filter { it.isDirectory && !it.name.startsWith(".") }
                .sortedBy { it.name }
                .forEach { child ->
                    // Do not follow symlinks: a linked folder could loop or
                    // pull skills in from outside the layer. This also keeps
                    // canonical top-level skills from reappearing through
                    // category symlink views as grouped duplicates.
                    if (Files.isSymbolicLink(child.toPath())) return@forEach
                    if (child.canonicalFile.parentFile?.canonicalPath != current.canonicalPath) return@forEach
                    // Underscore containers are views or metadata, for
                    // example _categories. A real underscore skill folder
                    // with its own SKILL.md still loads.
                    if (child.name.startsWith("_") && !File(child, "SKILL.md").isFile) return@forEach
                    val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                    val skillMd = File(child, "SKILL.md")
                    if (!skillMd.isFile) {
                        if (groupDepth < MAX_GROUP_DEPTH) walk(child, rel, groupDepth + 1)
                        return@forEach
                    }
                    val content = runCatching { skillMd.readText() }.getOrNull() ?: return@forEach
                    val files = mutableMapOf<String, String>()
                    for (folder in SUPPORT_DIRS) {
                        val sub = File(child, folder)
                        if (!sub.isDirectory) continue
                        sub.walkTopDown().filter { it.isFile }.forEach { f ->
                            val fileRel = "${folder}/${f.relativeTo(sub).invariantSeparatorsPath}"
                            files[fileRel] = runCatching { f.readText() }.getOrDefault("")
                        }
                    }
                    out += Quad(child.name, content, files, rel)
                }
        }
        walk(dir, "", 0)
        return out.sortedBy { it.fourth }
    }

    private fun groupOf(relativeDir: String): String =
        relativeDir.substringBeforeLast('/', "").takeIf { '/' in relativeDir }.orEmpty()

    private fun readSupportFile(located: Located, filePath: String): String? {
        val cleaned = filePath.trim().replace('\\', '/').trimStart('/')
        if (cleaned.contains("..")) return null
        located.directory?.let { folder ->
            val file = folder.resolve(cleaned).canonicalFile
            if (!file.toPath().startsWith(folder.canonicalFile.toPath()) || !file.isFile) return null
            if (file.length() > MAX_SUPPORT_READ) return "File is ${file.length() / 1024} KiB, too large to show here. Path: ${file.path}"
            return file.readText()
        }
        val root = cleaned.substringBefore('/')
        if (root !in SUPPORT_DIRS) return null
        return located.support[cleaned]
    }

    private fun countOccurrences(haystack: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var idx = 0
        while (true) {
            val found = haystack.indexOf(needle, idx)
            if (found < 0) return count
            count++
            idx = found + needle.length
        }
    }

    private data class Quad(
        val first: String,
        val second: String,
        val third: Map<String, String>,
        val fourth: String,
    )

    companion object {
        val SUPPORT_DIRS = setOf("references", "templates", "scripts", "assets")
        /** Group folders may nest this deep: "medical" or "medical/usmle". */
        const val MAX_GROUP_DEPTH = 2
        val GROUP_SEGMENT = Regex("^[A-Za-z0-9][A-Za-z0-9 _-]{0,39}$")
        const val MAX_PLUGIN_DESCRIPTION = 1024
        private const val MAX_LISTED = 300
        private const val MAX_SUPPORT_READ = 256 * 1024

        fun loadBundledFromAssets(read: (String) -> String?, list: (String) -> List<String>): Map<String, BundledSkill> {
            val root = "skills"
            val names = list(root)
            val out = linkedMapOf<String, BundledSkill>()
            for (entry in names) {
                val skillMdPath = "$root/$entry/SKILL.md"
                val content = read(skillMdPath) ?: continue
                val parsed = runCatching { SkillParser.parse(content) }.getOrNull() ?: continue
                val files = mutableMapOf<String, String>()
                for (folder in SUPPORT_DIRS) {
                    val prefix = "$root/$entry/$folder"
                    collectAssetFiles(prefix, folder, read, list, files)
                }
                out[parsed.name] = BundledSkill(entry, content, files)
            }
            return out
        }

        private fun collectAssetFiles(
            assetDir: String,
            relPrefix: String,
            read: (String) -> String?,
            list: (String) -> List<String>,
            into: MutableMap<String, String>,
        ) {
            val children = list(assetDir)
            if (children.isEmpty()) {
                read(assetDir)?.let { into[relPrefix] = it }
                return
            }
            for (child in children) {
                collectAssetFiles("$assetDir/$child", "$relPrefix/$child", read, list, into)
            }
        }
    }
}

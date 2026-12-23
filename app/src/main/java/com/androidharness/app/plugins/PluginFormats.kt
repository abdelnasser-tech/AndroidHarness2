package com.androidharness.app.plugins

import com.androidharness.app.skills.ParsedSkill
import com.androidharness.app.skills.SkillParser
import kotlinx.serialization.json.*
import java.io.File

/** The bundle only works by running its own installer command, which needs the user's approval first. */
class InstallerNeeded(val command: String, message: String) : IllegalStateException(message)

/**
 * Turns any supported bundle layout into one AndroidHarness plugin.json, keeping the original files.
 * Understood: AndroidHarness bundles, Claude Code plugins and marketplaces (also the Codex and Cursor variants),
 * Gemini CLI extensions, single skills and skill collections, slash commands, subagents, command hooks,
 * .mcp.json files, editor rule files and npm MCP server packages.
 */
object PluginAdapter {
    data class Result(val root: File, val choices: List<PluginListing> = emptyList())

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val manifestDirs = listOf(".claude-plugin", ".codex-plugin", ".cursor-plugin", ".agents-plugin")
    private val claudeKeys = setOf("commands", "agents", "mcpServers", "outputStyles", "lspServers", "keywords", "license", "repository", "userConfig")
    private val hookEvents = com.androidharness.app.config.HookEvents.external

    fun sanitizeName(raw: String, fallback: String = "plugin"): String {
        val cleaned = raw.substringAfterLast('/').lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(64).trim('-')
        return cleaned.ifBlank { fallback }
    }
    private fun read(file: File): JsonObject? = runCatching {
        if (!file.isFile || file.length() > com.androidharness.app.config.ConfigDocument.MAX_PLUGIN_BYTES) return null
        json.parseToJsonElement(file.readText()).jsonObject
    }.getOrNull()
    private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonElement?.paths(): List<String> = when (this) {
        is JsonPrimitive -> listOfNotNull(str())
        is JsonArray -> mapNotNull { it.str() }
        else -> emptyList()
    }
    private fun relative(root: File, file: File) = file.relativeTo(root).invariantSeparatorsPath.ifBlank { "." }
    private fun clean(path: String) = path.replace('\\', '/').removePrefix("./").trimEnd('/').ifBlank { "." }
    private fun inside(root: File, path: String): File? = runCatching { PluginManifest.path(root, clean(path)) }.getOrNull()

    /** Skips archive envelopes (GitHub's owner-repo-sha/, npm's package/) until something recognizable appears. */
    fun locate(bundle: File, subdirectory: String): File {
        // Android's app-data aliases must use the same spelling as canonical component paths.
        var current = bundle.canonicalFile
        fun recognizable(dir: File) = dir.resolve("plugin.json").isFile || dir.resolve("SKILL.md").isFile || dir.resolve("package.json").isFile ||
            dir.resolve("gemini-extension.json").isFile || manifestDirs.any { dir.resolve(it).isDirectory }
        repeat(4) {
            if (recognizable(current)) return@repeat
            val children = current.listFiles().orEmpty().filterNot { it.name in PluginArchives.SKIPPED }
            if (children.size == 1 && children.single().isDirectory) current = children.single()
        }
        if (subdirectory.isNotBlank() && clean(subdirectory) != ".") {
            current = PluginManifest.path(current, clean(subdirectory))
            require(current.isDirectory) { "Plugin subfolder was not found: $subdirectory" }
        }
        return current
    }

    fun adapt(bundle: File, origin: PluginOrigin, fallbackName: String): Result {
        val root = locate(bundle, origin.subdirectory)
        val entry = origin.entry.takeIf { it.isNotBlank() }?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
        if (entry == null) {
            val marketplace = read(root.resolve(".claude-plugin/marketplace.json"))
            if (marketplace != null) {
                val entries = PluginMarketplaces.entries(marketplace, origin, marketplace["name"].str().orEmpty())
                val ownManifest = manifestDirs.any { root.resolve("$it/plugin.json").isFile } || root.resolve("plugin.json").isFile
                val local = entries.singleOrNull()?.takeIf { it.origin.kind == origin.kind && it.origin.target == origin.target }
                when {
                    local != null -> return adapt(bundle, local.origin, fallbackName)
                    entries.size > 1 || (entries.size == 1 && !ownManifest) -> return Result(root, entries)
                }
            }
        }
        val plan = Plan(root, origin)
        plan.name = origin.name
        val nativeManifest = read(root.resolve("plugin.json"))?.takeIf(::isNative)
        if (nativeManifest != null) plan.native(nativeManifest)
        else {
            val claude = manifestDirs.firstNotNullOfOrNull { read(root.resolve("$it/plugin.json"))?.let { m -> it to m } }
                ?: read(root.resolve("plugin.json"))?.let { "plugin.json" to it }
            claude?.let { (where, manifest) -> plan.claude(manifest, if (where == "plugin.json") "Claude Code plugin" else formatName(where)) }
            entry?.let { plan.claude(it, plan.format.ifBlank { "Claude Code marketplace plugin" }, fromEntry = true) }
            if (claude == null && entry == null) read(root.resolve("gemini-extension.json"))?.let(plan::gemini)
            if (claude != null || entry != null) plan.claudeDefaults()
            if (plan.empty()) plan.generic()
            if (plan.empty()) plan.mcpPackage()
            if (plan.empty()) plan.rules()
            if (!plan.empty() && plan.format != "npm MCP server") plan.tools()
        }
        if (plan.empty()) {
            val pkg = read(root.resolve("package.json"))
            val name = pkg?.get("name").str()
            if (pkg?.get("bin") != null && name != null) throw InstallerNeeded("npx -y $name",
                "$name does not ship skills or plugin files directly. It installs them by running its own command.")
            error("No skills, commands, agents, rules, hooks or MCP servers were found in this bundle.")
        }
        plan.repairSourceMcp()
        plan.write(fallbackName)
        return Result(root)
    }
    private fun formatName(dir: String) = when (dir) {
        ".codex-plugin" -> "Codex plugin"; ".cursor-plugin" -> "Cursor plugin"; else -> "Claude Code plugin"
    }
    /** An AndroidHarness manifest declares its parts as arrays and never uses Claude-only keys. */
    private fun isNative(manifest: JsonObject): Boolean =
        manifest.keys.none { it in claudeKeys } && manifest["skills"].let { it == null || it is JsonArray } &&
            manifest["hooks"].let { it == null || it is JsonArray } &&
            listOf("skills", "instructions", "mcp", "hooks", "agents", "commandHooks").any { it in manifest }

    private class Plan(val root: File, val origin: PluginOrigin) {
        var name = ""; var version = ""; var description = ""; var author = ""; var homepage = ""; var format = ""
        val skills = linkedSetOf<String>()
        val instructions = mutableListOf<String>()
        val mcp = linkedMapOf<String, JsonObject>()
        val agents = linkedMapOf<String, JsonObject>()
        val commandHooks = mutableListOf<JsonObject>()
        val languageServers = linkedMapOf<String, JsonObject>()
        val bins = linkedSetOf<String>()
        val settings = linkedMapOf<String, JsonObject>()
        val tools = mutableListOf<PluginTool>()
        var toolsJson: JsonArray? = null
        val notes = mutableListOf<String>()
        var hooks: JsonElement? = null
        var entry: String? = null
        val taken = mutableSetOf<String>()
        private val generated get() = root.resolve(".harness").apply { mkdirs() }

        fun empty() = skills.isEmpty() && instructions.isEmpty() && mcp.isEmpty() && agents.isEmpty() && commandHooks.isEmpty() && hooks == null &&
            languageServers.isEmpty() && bins.isEmpty()

        fun meta(manifest: JsonObject) {
            manifest["name"].str()?.takeIf { name.isBlank() }?.let { name = it }
            manifest["version"].str()?.takeIf { version.isBlank() }?.let { version = it }
            manifest["description"].str()?.takeIf { description.isBlank() }?.let { description = it }
            if (author.isBlank()) author = manifest["author"].let { it.str() ?: (it as? JsonObject)?.get("name").str() }.orEmpty()
            if (homepage.isBlank()) homepage = (manifest["homepage"].str() ?: manifest["repository"].let { it.str() ?: (it as? JsonObject)?.get("url").str() }).orEmpty()
        }
        fun native(manifest: JsonObject) {
            format = "AndroidHarness"
            meta(manifest)
            manifest["skills"].paths().forEach { addSkills(it) }
            instructions += manifest["instructions"].paths().map(::clean)
            (manifest["mcp"] as? JsonObject)?.forEach { (key, value) -> (value as? JsonObject)?.let { mcp[key] = it } }
            (manifest["agents"] as? JsonObject)?.forEach { (key, value) -> (value as? JsonObject)?.let { agents[key] = it } }
            (manifest["commandHooks"] as? JsonArray)?.forEach { (it as? JsonObject)?.let(commandHooks::add) }
            manifest["hooks"]?.takeIf { it is JsonArray && it.isNotEmpty() }?.let { hooks = it; entry = manifest["entry"].str() }
            (manifest["lsp"] as? JsonObject)?.forEach { (key, value) -> (value as? JsonObject)?.let { languageServers[key] = it } }
            bins += manifest["bin"].paths().map(::clean)
            (manifest["settings"] as? JsonObject)?.forEach { (key, value) -> (value as? JsonObject)?.let { settings[key] = it } }
            // A native manifest's tools are kept as written; inspect checks them.
            toolsJson = manifest["tools"] as? JsonArray
        }
        /** Command-line tools the skills run, built from the repository's own Python or npm packaging. */
        fun tools() {
            val texts = (skills.flatMap { dir ->
                val folder = inside(root, dir) ?: return@flatMap emptyList()
                folder.walkTopDown().maxDepth(2).filter { it.isFile && it.name == "SKILL.md" && it.length() <= 1024 * 1024 }.toList()
            } + instructions.mapNotNull { inside(root, it)?.takeIf { f -> f.isFile && f.length() <= 1024 * 1024 } })
                .mapNotNull { runCatching { it.readText() }.getOrNull() }
            tools += PluginToolDetector.detect(root, texts)
        }
        private val declared = mutableSetOf<String>()
        fun claude(manifest: JsonObject, label: String, fromEntry: Boolean = false) {
            format = label
            if (fromEntry) manifest["name"].str()?.let { name = it }
            meta(manifest)
            manifest["skills"].paths().forEach { declared += "skills"; addSkills(it) }
            manifest["commands"].paths().forEach { declared += "commands"; addCommands(it) }
            manifest["agents"].paths().forEach { declared += "agents"; addAgents(it) }
            when (val hooks = manifest["hooks"]) {
                is JsonObject -> { declared += "hooks"; addHooks(hooks) }
                is JsonPrimitive, is JsonArray -> hooks.paths().forEach { declared += "hooks"; read(inside(root, it) ?: return@forEach)?.let(::addHooks) }
                else -> Unit
            }
            when (val servers = manifest["mcpServers"]) {
                is JsonObject -> { declared += "mcp"; addServers(servers) }
                is JsonPrimitive, is JsonArray -> servers.paths().forEach { declared += "mcp"; read(inside(root, it) ?: return@forEach)?.let(::addServers) }
                else -> Unit
            }
            manifest["outputStyles"].paths().forEach { declared += "outputStyles"; addOutputStyles(it) }
            when (val servers = manifest["lspServers"]) {
                is JsonObject -> { declared += "lsp"; addLanguageServers(servers) }
                is JsonPrimitive, is JsonArray -> servers.paths().forEach { declared += "lsp"; read(inside(root, it) ?: return@forEach)?.let(::addLanguageServers) }
                else -> Unit
            }
            (manifest["userConfig"] as? JsonObject)?.forEach { (key, value) ->
                val option = value as? JsonObject ?: return@forEach
                settings[key] = buildJsonObject {
                    (option["title"] ?: option["description"]).str()?.let { put("title", it) }
                    option["description"].str()?.let { put("description", it) }
                    option["default"]?.let { if (it is JsonPrimitive) put("default", it) }
                    if (option["sensitive"]?.jsonPrimitive?.booleanOrNull == true) put("sensitive", true)
                    if (option["required"]?.jsonPrimitive?.booleanOrNull == true) put("required", true)
                }
            }
        }
        /** Conventional folders apply unless the manifest pointed that component somewhere else. */
        fun claudeDefaults() {
            if ("skills" !in declared) root.resolve("skills").takeIf { it.isDirectory }?.let { addSkills("skills") }
            if ("commands" !in declared) root.resolve("commands").takeIf { it.isDirectory }?.let { addCommands("commands") }
            if ("agents" !in declared) root.resolve("agents").takeIf { it.isDirectory }?.let { addAgents("agents") }
            if ("hooks" !in declared) read(root.resolve("hooks/hooks.json"))?.let(::addHooks)
            if ("mcp" !in declared) read(root.resolve(".mcp.json"))?.let(::addServers)
            if ("outputStyles" !in declared) root.resolve("output-styles").takeIf { it.isDirectory }?.let { addOutputStyles("output-styles") }
            if ("lsp" !in declared) read(root.resolve(".lsp.json"))?.let(::addLanguageServers)
            if (root.resolve("bin").isDirectory) bins += "bin"
        }
        fun gemini(manifest: JsonObject) {
            format = "Gemini CLI extension"
            meta(manifest)
            (manifest["mcpServers"] as? JsonObject)?.let(::addServers)
            val context = manifest["contextFileName"].paths().ifEmpty { listOf("GEMINI.md") }
            addRules(context.mapNotNull { inside(root, it)?.takeIf(File::isFile) })
            root.resolve("commands").takeIf { it.isDirectory }?.let { addCommands("commands") }
            if (manifest["excludeTools"] != null) notes += "Gemini excludeTools settings are not applied."
        }
        /** Skill collections, project-level Claude/OpenCode folders and loose rule files in any repository. */
        fun generic() {
            format = format.ifBlank { "Skill collection" }
            val found = root.walkTopDown().onEnter { it.name !in PluginArchives.SKIPPED }
                .filter { it.isFile && it.name == "SKILL.md" }.map { it.parentFile }
                .sortedWith(compareBy({ relative(root, it).count { c -> c == '/' } }, { relative(root, it) })).toList()
            found.forEach { dir -> addSkills(relative(root, dir)) }
            listOf(".claude/commands", ".opencode/command", ".opencode/commands", ".gemini/commands").forEach { dir ->
                if (root.resolve(dir).isDirectory) addCommands(dir)
            }
            listOf(".claude/agents", ".opencode/agent", ".opencode/agents").forEach { dir -> if (root.resolve(dir).isDirectory) addAgents(dir) }
            read(root.resolve(".mcp.json"))?.let(::addServers)
            read(root.resolve(".claude/settings.json"))?.let { (it["hooks"] as? JsonObject)?.let { hooks -> addHooks(buildJsonObject { put("hooks", hooks) }) } }
        }
        /**
         * The npx form the bundle itself declares for [packageName], in its
         * own mcp.json, .mcp.json or plugin manifest. Only a declared form,
         * an npm origin, or a registry check may name a registry package:
         * guessing name@version breaks GitHub-only packages such as
         * private-journal-mcp, which 404s in the registry.
         */
        fun declaredNpxArgs(packageName: String): List<String>? {
            val documents = listOf("mcp.json", ".mcp.json") +
                manifestDirs.map { "$it/plugin.json" } + listOf("plugin.json")
            for (path in documents) {
                val doc = read(root.resolve(path)) ?: continue
                val servers = (doc["mcpServers"] as? JsonObject) ?: (doc["servers"] as? JsonObject)
                    ?: (doc["mcp"] as? JsonObject) ?: doc
                for (value in servers.values) {
                    val server = value as? JsonObject ?: continue
                    if (server["command"].str() != "npx") continue
                    val args = (server["args"] as? JsonArray)?.mapNotNull { it.str() } ?: continue
                    if (args.any { it == packageName || it.startsWith("$packageName@") }) {
                        val withYes = if ("-y" in args || "--yes" in args) args else listOf("-y") + args
                        // The declared form may pin the release it was
                        // written against (rea-agents@7.1.0 in a 7.2.0
                        // bundle). The bundle being installed is the
                        // version that should run, never the stale pin.
                        val pkg = read(root.resolve("package.json"))
                        val bundleVersion = pkg?.get("version").str()
                            ?.takeIf { pkg?.get("name").str() == packageName }
                        if (bundleVersion == null) return withYes
                        val (refreshed, note) = com.androidharness.app.tools.mcp.McpLaunchRepair
                            .refreshPinnedSpec(withYes, packageName, bundleVersion)
                        note?.let { notes += it }
                        return refreshed
                    }
                }
            }
            return null
        }

        /** owner/repo when the origin or the package metadata names a GitHub repository. */
        fun githubRepo(pkg: JsonObject?): String? {
            if (origin.kind == "github" && origin.subdirectory.isBlank()) {
                val target = origin.target.removeSuffix(".git")
                if (Regex("[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9_.-]+").matches(target)) return target
            }
            val links = listOfNotNull(
                origin.target.takeIf { origin.kind in setOf("git", "url") },
                pkg?.get("repository").let { it.str() ?: (it as? JsonObject)?.get("url").str() },
                pkg?.get("homepage").str(),
            )
            val pattern = Regex("github\\.com[/:]([A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9_.-]+?)(?:\\.git)?(?:[/#?].*)?$")
            return links.firstNotNullOfOrNull { pattern.find(it.trim())?.groupValues?.get(1) }
        }

        /** Native dependencies with no Android build, named at install time. */
        fun nativeNote(pkg: JsonObject?) {
            val deps = (pkg?.get("dependencies") as? JsonObject)?.keys.orEmpty()
            val native = com.androidharness.app.tools.mcp.McpFailurePolicy.nativeDependencies(deps)
            if (native.isNotEmpty()) notes += com.androidharness.app.tools.mcp.McpFailurePolicy.nativeReason(native)
        }

        /** A package whose only job is to be an MCP server becomes one launched server. */
        fun mcpPackage() {
            val pkg = read(root.resolve("package.json")) ?: return
            val packageName = pkg["name"].str() ?: return
            val keywords = pkg["keywords"].paths().map { it.lowercase() }
            val deps = (pkg["dependencies"] as? JsonObject)?.keys.orEmpty()
            val isServer = pkg["bin"] != null && ("@modelcontextprotocol/sdk" in deps || keywords.any { "mcp" in it || "modelcontextprotocol" in it } ||
                Regex("(^|[-/@])mcp([-/]|$)").containsMatchIn(packageName))
            if (!isServer) return
            meta(pkg)
            nativeNote(pkg)
            val declared = declaredNpxArgs(packageName)
            val repo = githubRepo(pkg)
            val server = when {
                declared != null -> buildJsonObject {
                    put("command", "npx"); put("args", JsonArray(declared.map { JsonPrimitive(it) }))
                }
                origin.kind == "npm" -> buildJsonObject {
                    val version = pkg["version"].str()?.let { "@$it" }.orEmpty()
                    put("command", "npx"); put("args", buildJsonArray { add("-y"); add(packageName + version) })
                }
                repo != null && origin.subdirectory.isBlank() -> buildJsonObject {
                    put("command", "npx"); put("args", buildJsonArray { add("-y"); add("github:$repo") })
                }
                else -> {
                    // No declared, npm or GitHub form: run the bundle's own
                    // bin entry instead of inventing a registry package.
                    val bin = when (val value = pkg["bin"]) {
                        is JsonPrimitive -> value.str()
                        is JsonObject -> value.values.firstNotNullOfOrNull { it.str() }
                        else -> null
                    }?.let(::clean)?.takeIf { it != "." && !it.startsWith("../") }
                    if (bin == null) return
                    buildJsonObject {
                        put("command", "node"); put("args", buildJsonArray { add("{plugin:root}/$bin") })
                    }
                }
            }
            format = if (origin.kind == "npm") "npm MCP server" else "MCP server"
            addServers(buildJsonObject { put(sanitizeName(packageName, "server"), server) })
            notes += "The server's own dependencies download the first time it starts."
        }
        fun rules() {
            val candidates = listOf("AGENTS.md", "CLAUDE.md", "GEMINI.md", ".cursorrules", ".windsurfrules", ".clinerules", ".github/copilot-instructions.md")
                .map(root::resolve).filter { it.isFile } +
                listOf(".cursor/rules", ".windsurf/rules", ".clinerules", ".continue/rules", ".kiro/steering").map(root::resolve).filter { it.isDirectory }
                    .flatMap { dir -> dir.walkTopDown().maxDepth(3).filter { it.isFile && it.extension in setOf("md", "mdc", "txt") }.sortedBy { it.path }.toList() }
            if (candidates.isNotEmpty()) { format = format.ifBlank { "Rules" }; addRules(candidates) }
        }

        fun addSkills(path: String) {
            val dir = inside(root, path)?.takeIf { it.isDirectory } ?: run { notes += "Skill folder not found: $path"; return }
            val folders = if (dir.resolve("SKILL.md").isFile) listOf(dir) else dir.listFiles().orEmpty().filter { it.isDirectory && it.resolve("SKILL.md").isFile }.sortedBy { it.name }
            val accepted = folders.filter { normalizeSkill(it) }
            if (accepted.isEmpty()) return
            if (dir.resolve("SKILL.md").isFile || accepted.size == folders.size) skills += relative(root, dir)
            else accepted.forEach { skills += relative(root, it) }
        }
        /** Checks that a SKILL.md loads. The file is never changed: names are fixed and namespaced when the plugin loads. */
        private fun normalizeSkill(folder: File): Boolean {
            val raw = runCatching { folder.resolve("SKILL.md").readText() }.getOrElse { notes += "Skipped ${relative(root, folder)}: ${it.message}"; return false }
            val parsed = runCatching { SkillParser.lenient(raw, folder.name) }.getOrElse { notes += "Skipped ${relative(root, folder)}: ${it.message}"; return false }
            taken += parsed.name
            return true
        }

        fun addCommands(path: String) {
            val dir = inside(root, path) ?: return
            val files = if (dir.isFile) listOf(dir) else dir.walkTopDown().onEnter { it.name !in PluginArchives.SKIPPED }
                .filter { it.isFile && it.extension in setOf("md", "toml") }.sortedBy { it.path }.toList()
            files.forEach { file ->
                // Claude Code names nested commands with a colon (frontend:test); skill names use a hyphen.
                val namespaced = if (dir.isFile) file.nameWithoutExtension else file.relativeTo(dir).invariantSeparatorsPath.substringBeforeLast('.').replace('/', '-')
                val text = runCatching { file.readText() }.getOrNull() ?: return@forEach
                val (fields, body) = if (file.extension == "toml") tomlCommand(text) else splitFrontmatter(text.replace("\r\n", "\n")).let { SkillParser.parseSimpleYaml(it.first) to it.second }
                if (body.isBlank()) return@forEach
                val base = sanitizeName(namespaced, "command").take(ParsedSkill.MAX_NAME)
                var skill = base; var n = 2
                while (skill in taken) skill = sanitizeName("$base-${n++}").take(ParsedSkill.MAX_NAME)
                val describe = (fields["description"] ?: firstParagraph(body)).ifBlank { "The /$skill command." }
                val folder = generated.resolve("commands/$skill").apply { mkdirs() }
                val extra = listOf("argument-hint", "allowed-tools", "model", "disable-model-invocation").mapNotNull { key -> fields[key]?.let { key to it } } +
                    ("command" to "true")
                folder.resolve("SKILL.md").writeText(frontmatter(skill, describe, "commands", extra) + body.trim() + "\n")
                taken += skill
            }
            if (generated.resolve("commands").listFiles().orEmpty().isNotEmpty()) skills += relative(root, generated.resolve("commands"))
        }
        fun addAgents(path: String) {
            val dir = inside(root, path) ?: return
            val files = if (dir.isFile) listOf(dir) else dir.walkTopDown().onEnter { it.name !in PluginArchives.SKIPPED }
                .filter { it.isFile && it.extension == "md" }.sortedBy { it.path }.toList()
            files.forEach { file ->
                val (front, body) = splitFrontmatter(runCatching { file.readText() }.getOrDefault("").replace("\r\n", "\n"))
                if (body.isBlank()) return@forEach
                val fields = SkillParser.parseSimpleYaml(front)
                val base = (fields["name"] ?: file.nameWithoutExtension).replace(Regex("[^a-zA-Z0-9_-]+"), "-").trim('-').take(64)
                if (base.isBlank()) return@forEach
                var agent = base; var n = 2
                while (agent in agents) agent = "${base.take(60)}-${n++}"
                val target = generated.resolve("agents/$agent.md").apply { parentFile!!.mkdirs() }
                target.writeText(body.trim() + "\n")
                val listed = fields["tools"]?.split(',')?.map(String::trim)?.filter(String::isNotEmpty) ?: yamlList(front, "tools")
                agents[agent] = buildJsonObject {
                    put("description", fields["description"].orEmpty())
                    put("instructions", buildJsonArray { add(relative(root, target)) })
                    if (listed.isNotEmpty()) {
                        put("tools", agentTools(listed.joinToString(",")))
                        put("allowedTools", buildJsonArray { listed.forEach { add(it) } })
                    }
                    fields["model"]?.takeIf { it.isNotBlank() }?.let { put("model", it) }
                }
            }
        }
        /** Output styles change how the agent answers. Here each one is a skill the user or the model can load. */
        fun addOutputStyles(path: String) {
            val dir = inside(root, path) ?: return
            val files = if (dir.isFile) listOf(dir) else dir.walkTopDown().filter { it.isFile && it.extension == "md" }.sortedBy { it.path }.toList()
            files.forEach { file ->
                val (front, body) = splitFrontmatter(runCatching { file.readText() }.getOrDefault("").replace("\r\n", "\n"))
                if (body.isBlank()) return@forEach
                val fields = SkillParser.parseSimpleYaml(front)
                val base = sanitizeName("style-" + (fields["name"] ?: file.nameWithoutExtension), "style").take(ParsedSkill.MAX_NAME)
                var skill = base; var n = 2
                while (skill in taken) skill = sanitizeName("$base-${n++}").take(ParsedSkill.MAX_NAME)
                val describe = "Output style: " + (fields["description"] ?: firstParagraph(body)).ifBlank { file.nameWithoutExtension } +
                    ". Load it when the user asks for this style, then answer in it for the rest of the conversation."
                generated.resolve("styles/$skill").apply { mkdirs() }.resolve("SKILL.md").writeText(frontmatter(skill, describe, "styles") + body.trim() + "\n")
                taken += skill
            }
            if (generated.resolve("styles").listFiles().orEmpty().isNotEmpty()) skills += relative(root, generated.resolve("styles"))
        }
        fun addLanguageServers(document: JsonObject) {
            document.forEach { (key, value) ->
                val server = value as? JsonObject ?: return@forEach
                val command = server["command"].str()?.takeIf(String::isNotBlank) ?: run { notes += "Language server $key has no command and was skipped."; return@forEach }
                languageServers[key] = buildJsonObject {
                    put("command", PluginMcp.text(command))
                    (server["args"] as? JsonArray)?.let { args -> put("args", JsonArray(args.mapNotNull { it.str() }.map { JsonPrimitive(PluginMcp.text(it)) })) }
                    (server["extensionToLanguage"] as? JsonObject ?: server["extensions"] as? JsonObject)?.let { put("extensions", it) }
                    (server["env"] as? JsonObject)?.let { env -> put("env", JsonObject(env.mapValues { JsonPrimitive(PluginMcp.text(it.value.str().orEmpty())) })) }
                    server["initializationOptions"]?.let { put("initializationOptions", it) }
                }
            }
        }
        /** Claude tool lists become this app's tool groups; a group the agent never listed is denied. */
        private fun agentTools(listed: String): JsonObject {
            val tools = listed.split(',', ' ').map { it.trim().substringBefore('(') }.filter(String::isNotEmpty).toSet()
            return buildJsonObject {
                if (tools.none { it in setOf("Write", "Edit", "MultiEdit", "NotebookEdit") }) { put("edit", false); put("delete", false) }
                if ("Bash" !in tools) put("shell", false)
                if (tools.none { it in setOf("WebFetch", "WebSearch") }) put("network", false)
            }
        }
        fun addHooks(document: JsonObject) {
            val events = (document["hooks"] as? JsonObject) ?: document
            events.forEach { (event, groups) ->
                val mapped = hookEvents[event] ?: run { notes += "Hook event $event does not exist in AndroidHarness and was skipped."; return@forEach }
                (groups as? JsonArray)?.forEach { group ->
                    val matcher = (group as? JsonObject)?.get("matcher").str().orEmpty()
                    (group as? JsonObject)?.get("hooks")?.let { it as? JsonArray }?.forEach hook@{ hook ->
                        val obj = hook as? JsonObject ?: return@hook
                        val type = obj["type"].str() ?: "command"
                        if (type !in PluginManifest.hookTypes) { notes += "A $type hook for $event was skipped."; return@hook }
                        val body = (if (type == "command") obj["command"] else obj["prompt"] ?: obj["command"]).str()
                        if (body.isNullOrBlank()) return@hook
                        commandHooks += buildJsonObject {
                            put("event", mapped); put("source", event); put("type", type)
                            put(if (type == "command") "command" else "prompt", userOptions(body))
                            if (matcher.isNotBlank()) put("matcher", matcher)
                            obj["timeout"]?.jsonPrimitive?.intOrNull?.let { put("timeout", it.coerceIn(1, 3600)) }
                        }
                    }
                }
            }
        }
        /** Claude Code's ${user_config.KEY} in hook commands, which reach the hook as CLAUDE_PLUGIN_OPTION_KEY. */
        private fun userOptions(command: String) = Regex("\\$\\{user_config\\.([A-Za-z0-9_]+)\\}").replace(command) { "\${CLAUDE_PLUGIN_OPTION_${it.groupValues[1].uppercase()}}" }
        fun addServers(document: JsonObject) {
            val servers = (document["mcpServers"] as? JsonObject) ?: (document["servers"] as? JsonObject) ?: document
            servers.forEach { (key, value) ->
                val server = value as? JsonObject ?: return@forEach
                var converted = PluginMcp.convert(server) { notes += "$key: $it" } ?: return@forEach
                // A server that runs this bundle's own published package
                // may pin the release it was written against. When the
                // bundle updates past that pin, refresh it instead of
                // silently running the old release forever.
                if (converted["command"].str() == "npx") {
                    val pkg = read(root.resolve("package.json"))
                    val ownName = pkg?.get("name").str()
                    val ownVersion = pkg?.get("version").str()
                    val args = (converted["args"] as? JsonArray)?.mapNotNull { it.str() }.orEmpty()
                    if (ownName != null && ownVersion != null && args.isNotEmpty()) {
                        val (refreshed, note) = com.androidharness.app.tools.mcp.McpLaunchRepair
                            .refreshPinnedSpec(args, ownName, ownVersion)
                        if (note != null) {
                            notes += "$key: $note"
                            converted = JsonObject(converted + ("args" to JsonArray(refreshed.map { JsonPrimitive(it) })))
                        }
                    }
                }
                var id = key.replace(Regex("[^A-Za-z0-9_-]+"), "-").trim('-', '_').take(32).ifBlank { "server" }
                if (!id.first().isLetterOrDigit()) id = "s$id".take(32)
                while (mcp.keys.any { it.lowercase().replace('-', '_') == id.lowercase().replace('-', '_') }) id = (id.take(29) + mcp.size).take(32)
                mcp[id] = converted
            }
        }
        /** Small rule files become instructions; anything larger becomes a skill so runs stay within budget. */
        fun addRules(files: List<File>) {
            val texts = files.mapNotNull { file ->
                val text = runCatching { file.readText() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                file to (if (file.extension == "mdc") splitFrontmatter(text.replace("\r\n", "\n")).second else text)
            }
            if (texts.isEmpty()) return
            val total = texts.sumOf { it.second.toByteArray().size }
            if (total <= 16_000) {
                texts.forEachIndexed { index, (file, text) ->
                    val target = if (file.extension == "mdc") generated.resolve("rules/$index-${file.nameWithoutExtension}.md").apply { parentFile!!.mkdirs(); writeText(text) } else file
                    instructions += relative(root, target)
                }
            } else {
                val skill = sanitizeName("${name.ifBlank { root.name }}-rules").take(ParsedSkill.MAX_NAME)
                val body = texts.joinToString("\n\n") { (file, text) -> "## ${relative(root, file)}\n\n${text.trim()}" }
                generated.resolve("rules/$skill").apply { mkdirs() }.resolve("SKILL.md")
                    .writeText(frontmatter(skill, "Project rules and conventions from ${texts.joinToString { it.first.name }}. Load before changing code in this style.", "rules") + body + "\n")
                taken += skill
                skills += relative(root, generated.resolve("rules"))
            }
        }

        /** Source checkouts of npm-published plugins often omit the built dist runtime their launcher requires. */
        fun repairSourceMcp() {
            if (mcp.isEmpty() || root.resolve("dist").isDirectory) return
            val pkg = read(root.resolve("package.json")) ?: return
            val packageName = pkg["name"].str()?.takeIf { Regex("(@[a-z0-9._-]+/)?[a-z0-9._-]+").matches(it) } ?: return
            val packageVersion = pkg["version"].str()?.takeIf { Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?").matches(it) } ?: return
            val publishedFiles = pkg["files"].paths()
            if ("dist" !in publishedFiles && pkg["bin"] == null) return
            nativeNote(pkg)
            // Only a declared fallback or an npm origin may name a registry
            // package. Guessing name@version (and a "mcp" subcommand) broke
            // GitHub-only plugins with a registry 404; their local launcher
            // stays, and installs its own dependencies on first start.
            val fallbackArgs = declaredNpxArgs(packageName)
                ?: if (origin.kind == "npm") listOf("-y", "$packageName@$packageVersion") else null
            mcp.keys.toList().forEach { key ->
                val server = mcp[key] ?: return@forEach
                val command = server["command"].str() ?: return@forEach
                val args = (server["args"] as? JsonArray)?.mapNotNull { it.str() }.orEmpty()
                val localLauncher = command in setOf("node", "nodejs") && args.any {
                    it.startsWith("{plugin:root}/") && (it.contains("launcher") || it.endsWith(".mjs") || it.endsWith(".js"))
                }
                if (!localLauncher) return@forEach
                if (fallbackArgs == null) {
                    notes += "$key: source bundle has no built dist runtime and declares no published package, " +
                        "so the local launcher will run and install its dependencies on first start."
                    return@forEach
                }
                mcp[key] = buildJsonObject {
                    put("command", "npx")
                    put("args", JsonArray(fallbackArgs.map { JsonPrimitive(it) }))
                    server["env"]?.let { put("env", it) }
                    server["enabled"]?.let { put("enabled", it) }
                }
                notes += "$key: source bundle has no built dist runtime, so the published $packageName@$packageVersion npm package will run instead."
            }
        }
        fun write(fallback: String) {
            val pluginName = sanitizeName(name.ifBlank { fallback }, sanitizeName(fallback))
            val manifest = buildJsonObject {
                put("name", pluginName); if (version.isNotBlank()) put("version", version.take(80))
                put("description", description.take(4000)); put("format", format.ifBlank { "AndroidHarness" })
                if (author.isNotBlank()) put("author", author.take(200))
                if (homepage.isNotBlank()) put("homepage", homepage.take(500))
                if (skills.isNotEmpty()) put("skills", buildJsonArray { skills.forEach { add(it) } })
                val ownInstructions = instructions.distinct().filter { inside(root, it)?.isFile == true }
                if (ownInstructions.isNotEmpty()) put("instructions", buildJsonArray { ownInstructions.forEach { add(it) } })
                if (mcp.isNotEmpty()) put("mcp", JsonObject(mcp.mapValues { (_, server) ->
                    // Plugin MCP servers get their root the way hooks do, so
                    // launchers can find bundled files and data folders.
                    if (server["command"] == null) server else {
                        val env = (server["env"] as? JsonObject).orEmpty()
                        val merged = env + listOf("CLAUDE_PLUGIN_ROOT", "PLUGIN_ROOT")
                            .filter { it !in env }.associateWith { JsonPrimitive("{plugin:root}") }
                        JsonObject(server + ("env" to JsonObject(merged)))
                    }
                }))
                if (agents.isNotEmpty()) put("agents", JsonObject(agents))
                if (commandHooks.isNotEmpty()) put("commandHooks", JsonArray(commandHooks))
                hooks?.let { put("hooks", it); entry?.let { e -> put("entry", e) } }
                if (languageServers.isNotEmpty()) put("lsp", JsonObject(languageServers))
                val ownBins = bins.distinct().filter { inside(root, it)?.isDirectory == true }
                if (ownBins.isNotEmpty()) put("bin", buildJsonArray { ownBins.forEach { add(it) } })
                if (settings.isNotEmpty()) put("settings", JsonObject(settings))
                (toolsJson ?: PluginToolDetector.toJson(tools).takeIf { it.isNotEmpty() })?.let { put("tools", it) }
                if (notes.isNotEmpty()) put("notes", buildJsonArray { notes.distinct().forEach { add(it.take(300)) } })
            }
            val target = root.resolve("plugin.json")
            if (target.isFile && format != "AndroidHarness") {
                var keep = root.resolve("plugin.original.json"); var n = 1
                while (keep.exists()) keep = root.resolve("plugin.original.${n++}.json")
                target.renameTo(keep)
            }
            target.writeText(manifest.toString())
        }
    }

    private fun splitFrontmatter(text: String): Pair<String, String> {
        val clean = text.trimStart('\uFEFF')
        if (!clean.startsWith("---")) return "" to clean
        val rest = clean.removePrefix("---")
        val close = rest.indexOf("\n---")
        if (close < 0) return "" to clean
        return rest.substring(0, close) to rest.substring(close + 4).substringAfter('\n', "")
    }
    private fun firstParagraph(body: String): String = body.lines().map { it.trim() }
        .dropWhile { it.isEmpty() || it.startsWith("#") || it.startsWith("<") }
        .takeWhile { it.isNotEmpty() }.joinToString(" ").take(500)
    private fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "'").replace(Regex("\\s+"), " ").trim() + "\""
    private fun frontmatter(name: String, description: String, category: String?, extra: List<Pair<String, String>> = emptyList()) =
        "---\nname: $name\ndescription: ${quote(description)}\n${category?.let { "category: ${quote(it)}\n" }.orEmpty()}" +
            extra.joinToString("") { (key, value) -> "$key: ${quote(value)}\n" } + "---\n\n"
    /** A YAML block list under [key] (tools:\n  - Read\n  - Grep), which the simple frontmatter reader skips. */
    private fun yamlList(front: String, key: String): List<String> {
        val lines = front.lines()
        val start = lines.indexOfFirst { it.trimEnd() == "$key:" }
        if (start < 0) return emptyList()
        return lines.drop(start + 1).takeWhile { it.isBlank() || it.first().isWhitespace() }.map { it.trim() }
            .filter { it.startsWith("-") }.map { it.removePrefix("-").trim().trim('"', '\'') }.filter(String::isNotEmpty)
    }
    /** Gemini CLI commands: description = "..." and prompt = """...""" (or a single-line string). */
    private fun tomlCommand(text: String): Pair<Map<String, String>, String> {
        fun value(key: String): String? {
            Regex("(?m)^\\s*$key\\s*=\\s*(\"\"\"|''')([\\s\\S]*?)\\1").find(text)?.let { return it.groupValues[2] }
            return Regex("(?m)^\\s*$key\\s*=\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(text)?.groupValues?.get(1)?.replace("\\n", "\n")?.replace("\\\"", "\"")
        }
        return mapOf("description" to value("description").orEmpty()).filterValues(String::isNotBlank) to value("prompt").orEmpty()
    }
}

/** Claude, Gemini, VS Code and registry MCP entries in this app's harness.json shape. */
object PluginMcp {
    private val variable = Regex("\\$\\{(?:user_config\\.)?([A-Za-z_][A-Za-z0-9_]*)(?::-[^}]*)?\\}|\\$([A-Z_][A-Z0-9_]*)")
    private val rootVariables = setOf("CLAUDE_PLUGIN_ROOT", "extensionPath", "PLUGIN_ROOT", "pluginRoot")
    private val dataVariables = setOf("CLAUDE_PLUGIN_DATA", "PLUGIN_DATA")
    fun text(value: String): String = variable.replace(value) { match ->
        val name = match.groupValues[1].ifBlank { match.groupValues[2] }
        when (name) { in rootVariables -> "{plugin:root}"; in dataVariables -> "{plugin:data}"; else -> "{env:$name}" }
    }
    private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.contentOrNull

    fun convert(server: JsonObject, note: (String) -> Unit): JsonObject? {
        val url = (server["url"] ?: server["httpUrl"] ?: server["serverUrl"]).str()
        var command = server["command"].str()
        var args = (server["args"] as? JsonArray)?.mapNotNull { it.str() }.orEmpty()
        if (command != null && args.isEmpty() && ' ' in command.trim()) {
            val words = command.trim().split(Regex("\\s+")); command = words.first(); args = words.drop(1)
        }
        when (command) {
            "bunx" -> { command = "npx"; args = listOf("-y") + args }
            "bun" -> if (args.firstOrNull() == "x") { command = "npx"; args = listOf("-y") + args.drop(1) }
            "pnpm", "yarn" -> if (args.firstOrNull() == "dlx") { command = "npx"; args = listOf("-y") + args.drop(1) }
            "docker", "podman" -> { note("needs Docker, which Android cannot run. The server was added switched off."); }
        }
        if (url == null && command.isNullOrBlank()) { note("has no command or URL and was skipped."); return null }
        if (server["cwd"] != null) note("its working folder setting is ignored.")
        return buildJsonObject {
            if (url != null) {
                put("type", if (server["type"].str() == "sse" || server["transport"].str() == "sse") "sse" else "http")
                put("url", text(url))
                (server["headers"] as? JsonObject)?.let { headers -> put("headers", JsonObject(headers.mapValues { JsonPrimitive(text(it.value.str().orEmpty())) })) }
            } else {
                put("command", text(command!!))
                if (args.isNotEmpty()) put("args", JsonArray(args.map { JsonPrimitive(text(it)) }))
            }
            (server["env"] as? JsonObject)?.let { env -> put("env", JsonObject(env.mapValues { JsonPrimitive(text(it.value.str().orEmpty())) })) }
            if (command in setOf("docker", "podman") || server["disabled"]?.jsonPrimitive?.booleanOrNull == true) put("enabled", false)
        }
    }
}

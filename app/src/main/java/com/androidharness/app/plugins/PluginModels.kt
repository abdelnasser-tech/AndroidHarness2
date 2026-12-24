package com.androidharness.app.plugins

import com.androidharness.app.config.ConfigDocument
import com.androidharness.app.config.ConfigValidation
import com.androidharness.app.config.HarnessConfig
import com.androidharness.app.skills.SkillParser
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.File

/**
 * Where a plugin came from. [entry] holds a marketplace entry's JSON when the marketplace itself declares the
 * plugin's components, and [marketplace] names the marketplace repository it was chosen from.
 */
@Serializable
data class PluginOrigin(val kind: String, val target: String, val ref: String = "", val subdirectory: String = "",
    val entry: String = "", val marketplace: String = "", val name: String = "")

@Serializable
data class InstalledPlugin(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val origin: PluginOrigin,
    val revision: String,
    val scope: String,
    val scopeLabel: String,
    val directory: String,
    val digest: String,
    val enabled: Boolean = true,
    val installedAt: Long = System.currentTimeMillis(),
    val format: String = "",
    /** Project scopes where this plugin is switched on or off regardless of [enabled]. */
    val projectOverrides: Map<String, Boolean> = emptyMap(),
    /**
     * Whether the manager may update this plugin by itself when its source
     * has a newer version. Opt-in: new installs default off, and a stored
     * record without the field reads as off. An existing record's stored
     * choice is preserved across updates.
     */
    val autoUpdate: Boolean = false,
    /**
     * When the user (or an approved agent action) explicitly turned
     * auto-update on, epoch ms. 0 = never explicitly confirmed. Records
     * written before 4.1-82 have no field and decode as 0, so a legacy
     * autoUpdate=true from the old default-on era reads as unconfirmed
     * and stays paused until confirmed in Plugins.
     */
    val autoUpdateOptInAt: Long = 0,
    /** The last time the source was checked for an update, in epoch milliseconds. */
    val checkedAt: Long = 0,
    /** Last automatic-update failure, shown in the manager until a check succeeds. */
    val lastUpdateError: String = "",
    val lastUpdateErrorAt: Long = 0,
    /** Redacted copyable diagnostics for the last failed update attempt. */
    val lastUpdateDiagnostics: String = "",
    /** Last remote revision seen by a lightweight update check; empty when never checked. */
    val remoteRevision: String = "",
    val lastUpdateAttemptAt: Long = 0,
    /** up to date, plugin unchanged, updated, failed, or empty when never attempted. */
    val lastUpdateResult: String = "",
    val lastUpdatePhase: String = "",
    /** Where each of the plugin's command-line tools stands, so a skill whose tool is missing is never shown as ready. */
    val tools: List<PluginToolStatus> = emptyList(),
) {
    fun enabledIn(scope: String?): Boolean = scope?.let { projectOverrides[it] } ?: enabled

    /** Legacy default-on auto-update that nobody has confirmed yet: paused. */
    val autoUpdateUnconfirmed: Boolean get() = autoUpdate && autoUpdateOptInAt == 0L
}

/**
 * Display identity for plugins. Missing metadata stays missing: AH2 used to
 * invent version 0.0.0 and revisions such as config, installer, and local,
 * which looked like source-declared values. Legacy records carrying those
 * placeholders are normalized at display and comparison time. An explicit
 * 0.0.0 is kept only when the marketplace entry or MCP source declares it;
 * new installs store a blank version when none is declared, so a stored
 * 0.0.0 from a new bundle manifest is explicit.
 */
object PluginIdentity {
    private val placeholderRevisions = setOf("config", "installer", "local", "unknown")

    fun displayVersion(record: InstalledPlugin): String? {
        val version = record.version.trim().takeIf(String::isNotBlank) ?: return null
        if (version != "0.0.0") return version
        val entryVersion = runCatching {
            (Json.parseToJsonElement(record.origin.entry) as? JsonObject)
                ?.get("version")?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        }.getOrNull()
        return version.takeIf {
            entryVersion == "0.0.0" ||
                (record.origin.kind == "mcp" && record.origin.ref.trim() == "0.0.0") ||
                // Records installed after blank-version storage: origin entry
                // present without a version proves the placeholder case above;
                // a native/archive/folder bundle manifest declaring 0.0.0 is
                // the only remaining source, so keep it.
                (record.origin.entry.isBlank() && record.origin.kind in setOf("archive", "folder", "builtin"))
        }
    }

    fun versionLabel(record: InstalledPlugin): String = displayVersion(record) ?: "not declared"

    /** A listing version comes straight from its source, so explicit 0.0.0 stays. */
    fun displayVersion(listing: PluginListing): String? = listing.version.trim().takeIf(String::isNotBlank)

    fun displayRevision(revision: String): String? =
        revision.trim().takeIf { it.isNotBlank() && it.lowercase() !in placeholderRevisions }

    fun displayRevision(record: InstalledPlugin): String? = displayRevision(record.revision)

    fun revisionLabel(record: InstalledPlugin): String = displayRevision(record) ?: when (record.origin.kind) {
        "mcp" -> "not recorded (MCP configuration source)"
        "installer" -> "not recorded (installer source)"
        "archive", "folder" -> "not recorded (local source)"
        "builtin" -> "not recorded (built-in source)"
        else -> "not recorded"
    }

    /**
     * One inventory label for Settings, env_status, and app_plugins.
     * Missing version stays "not declared" with revision when recorded;
     * real versions stay exact. Update-check state is named so a stale
     * record is visible instead of silently disagreeing with the UI.
     *
     * [scope] is the current workspace's project scope, when known. The
     * enabled state shown is the state in that scope: a global plugin
     * switched off for this project must not read as active here, and one
     * switched on only here must not read as disabled.
     */
    fun inventoryLabel(record: InstalledPlugin, scope: String? = null): String = buildString {
        append(record.name)
        displayVersion(record)?.let { append(' ').append(it) }
            ?: append(" (version not declared")
        displayRevision(record)?.let { rev ->
            if (displayVersion(record) == null) append(", rev ").append(rev.take(12))
            else append(" rev ").append(rev.take(12))
        }
        if (displayVersion(record) == null) append(')')
        val override = scope?.let { record.projectOverrides[it] }
        when {
            override == false && record.enabled -> append(" (disabled for this project)")
            override == true && !record.enabled -> append(" (enabled for this project)")
            !record.enabledIn(scope) -> append(" (disabled)")
        }
        when {
            // A failed update gets the detailed [update failed: ...]
            // bracket below; [update: failed] beside it would say it twice.
            record.lastUpdateResult == "failed" && record.lastUpdateError.isNotBlank() -> Unit
            record.lastUpdateResult.isNotBlank() ->
                append(" [update: ").append(record.lastUpdateResult).append(']')
            record.checkedAt > 0 -> append(" [update checked]")
            else -> append(" [update not checked]")
        }
        record.tools.filter { it.state != PluginToolStatus.READY }.forEach { tool ->
            append(" [tool ").append(tool.name).append(": ").append(tool.state)
            tool.message.takeIf { it.isNotBlank() }?.let { append(", ").append(it.take(80)) }
            append(']')
        }
        if (record.lastUpdateError.isNotBlank()) append(" [update failed: ")
            .append(record.lastUpdateError.take(80)).append(']')
        displayRevision(record.remoteRevision)?.let {
            if (it != displayRevision(record)) append(" [remote rev ").append(it.take(12)).append(']')
        }
    }

    /**
     * env_status plugin lines for one workspace [scope]: plugins that
     * apply here first (active ones named with their description so the
     * model can judge relevance without being told a name), then
     * disabled-here ones, then a count of plugins installed only for
     * other projects, which must never read as usable here.
     *
     * [chatSection] is the Chat section, which runs with no plugin
     * configuration loaded: nothing is active there, whatever the
     * workspace scope says, so no line may claim otherwise. A null
     * [scope] (workspace unknown) only proves global plugins apply;
     * project-scoped ones are counted, never named as active here.
     * Output order follows [records] exactly, so the same state always
     * renders byte-identical lines.
     */
    fun envStatusLines(
        records: List<InstalledPlugin>,
        scope: String?,
        chatSection: Boolean = false,
    ): List<String> {
        if (records.isEmpty()) return emptyList()
        fun line(record: InstalledPlugin, labelScope: String?): String = buildString {
            append(inventoryLabel(record, labelScope))
            if (record.scope != "global") append(" [").append(record.scopeLabel).append(']')
            record.description.replace(Regex("\\s+"), " ").trim().take(160)
                .takeIf(String::isNotBlank)?.let { append(" — ").append(it) }
        }
        if (chatSection) return listOf(
            "not active in Chat (plugins apply in Code chats; do not use here): " +
                records.joinToString("; ") { line(it, null) })
        val applicable = records.filter { it.scope == "global" || it.scope == scope }
        val otherProjects = records.size - applicable.size
        val active = applicable.filter { it.enabledIn(scope) }
        val inactive = applicable.filterNot { it.enabledIn(scope) }
        return buildList {
            if (active.isNotEmpty()) add("active here, use unprompted when relevant: " +
                active.joinToString("; ") { line(it, scope) })
            if (inactive.isNotEmpty()) add("installed but not active here, do not use: " +
                inactive.joinToString("; ") { line(it, scope) })
            if (otherProjects > 0) add(if (scope == null)
                "$otherProjects installed for specific projects; workspace unknown here, not active here"
            else "$otherProjects installed only for other projects, not active here")
        }
    }

    fun sourceTypeLabel(record: InstalledPlugin): String = when (record.origin.kind) {
        "mcp" -> "MCP server configuration"
        "github" -> if (record.origin.marketplace.isNotBlank()) "GitHub marketplace plugin" else "GitHub plugin"
        "npm" -> "npm package"
        "installer" -> "Installer command"
        "archive" -> "Local archive"
        "folder" -> "Local folder"
        "builtin" -> "Built in"
        "url", "git" -> "Remote archive"
        else -> record.origin.kind.ifBlank { "Unknown source" }
    }
}

data class PluginContents(
    val name: String,
    val version: String,
    val description: String,
    val instructions: List<String>,
    val skills: List<String>,
    val servers: List<String>,
    val hooks: List<String>,
    val needsRuntime: Boolean,
    val warnings: List<String>,
    val agents: List<String> = emptyList(),
    val commandHooks: List<String> = emptyList(),
    val format: String = "AndroidHarness",
    val runtimes: List<String> = emptyList(),
    val languageServers: List<String> = emptyList(),
    val settings: List<String> = emptyList(),
    /** Command-line tools the plugin's skills run, installed from its own source after the plugin. */
    val tools: List<PluginTool> = emptyList(),
)

data class PreparedPlugin(val token: String, val root: File, val origin: PluginOrigin, val revision: String,
    val contents: PluginContents, val digest: String, val replacing: String? = null, val previousDigest: String? = null)

/** [kind] is plugin, skill, mcp or marketplace; [source] is the catalog that listed it. */
/** [stars], [updatedAt], [createdAt] and [downloads] are filled only when the source reports them; times are epoch milliseconds. */
data class PluginListing(val name: String, val description: String, val version: String, val origin: PluginOrigin,
    val publisher: String = "", val builtIn: Boolean = false, val kind: String = "plugin", val category: String = "",
    val source: String = "", val homepage: String = "", val stars: Int? = null, val updatedAt: Long? = null,
    val createdAt: Long? = null, val downloads: Long? = null)

/** Inspect the actual bundle; registry descriptions alone never establish compatibility. */
object PluginManifest {
    val known = setOf("name", "version", "description", "author", "homepage", "entry", "hooks", "skills", "instructions", "mcp",
        "agents", "commandHooks", "format", "notes", "lsp", "bin", "settings", "tools")
    /** JS hooks only see the events they could always see; command, prompt and agent hooks get every event. */
    val hookNames = setOf("session.start", "message.received", "prompt.before", "tool.before", "tool.after", "session.end")
    val commandHookNames get() = com.androidharness.app.config.HookEvents.all
    val hookTypes = setOf("command", "prompt", "agent")
    private val agentName = Regex("[a-zA-Z0-9_-]{1,64}")

    fun path(root: File, relative: String): File {
        require(relative.isNotBlank() && !relative.startsWith('/') && '\\' !in relative && ':' !in relative && '\u0000' !in relative &&
            relative.split('/').none { it == ".." }) { "A plugin path must stay inside its bundle: $relative" }
        return root.resolve(relative).canonicalFile.also {
            require(it.toPath().startsWith(root.canonicalFile.toPath())) { "Plugin path leaves its bundle: $relative" }
        }
    }
    internal fun text(file: File, cap: Int = 256 * 1024): String {
        require(file.isFile && file.length() <= cap) { "Missing or oversized plugin file: ${file.name}" }
        return file.inputStream().use { input ->
            val bytes = PluginArchives.readLimited(input, cap.toLong())
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        }
    }
    private fun componentPath(root: File, relative: String): File {
        require(!relative.startsWith('@') && !relative.startsWith("~/") && !relative.startsWith('!') &&
            relative.none { it == '*' || it == '?' }) { "Plugin components need literal bundle-relative paths: $relative" }
        return path(root, relative)
    }
    /** A skills entry is either one skill folder (it holds SKILL.md) or a folder of skill folders. */
    fun skillFolders(root: File, dir: String): List<File> {
        val folder = path(root, dir)
        require(folder.isDirectory) { "Skill folder is missing: $dir" }
        if (folder.resolve("SKILL.md").isFile) return listOf(folder)
        val children = folder.listFiles().orEmpty()
        require(children.size <= 1024) { "A plugin skill folder has too many entries." }
        return children.filter { it.isDirectory && it.resolve("SKILL.md").isFile }.sortedBy { it.name }
    }
    fun inspect(root: File): PluginContents {
        val file = path(root, "plugin.json")
        require(file.isFile) { "No plugin manifest found. Nothing in this bundle looks like a plugin, skill, command, agent or MCP server." }
        val raw = text(file, 64 * 1024 * 1024)
        val value = ConfigDocument.parse(raw, "plugin.json", maxBytes = ConfigDocument.MAX_PLUGIN_BYTES)
        val warnings = mutableListOf<String>()
        value.fields.keys.filter { it !in known }.forEach { warnings += "Ignored manifest field '$it'." }
        val name = value["name"]?.string().orEmpty()
        require(Regex("[a-z0-9][a-z0-9-]{0,63}").matches(name)) { "Plugin names need 1 to 64 lowercase letters, digits or '-'." }
        val version = value["version"]?.string().orEmpty().trim()
        require(version.none { it.isISOControl() }) { "plugin.json has an invalid version." }
        val description = value["description"]?.string().orEmpty()
        fun paths(key: String): List<String> {
            val field = value[key] ?: return emptyList()
            require(field.json is JsonArray && field.items.all { it.string() != null }) { "$key must be an array of paths." }
            return field.strings().distinct().onEach { componentPath(root, it) }
        }
        fun existing(relative: String) = require(componentPath(root, relative).isFile) { "Missing plugin file: $relative" }
        val instructions = paths("instructions").onEach(::existing)
        val skillNames = mutableListOf<String>()
        paths("skills").forEach { dir ->
            skillFolders(root, dir).forEach { folder ->
                runCatching { SkillParser.lenient(text(folder.resolve("SKILL.md"), 64 * 1024 * 1024), folder.name).name }
                    .onSuccess { skillNames += it }
                    .onFailure { warnings += "Skipped skill ${folder.name}: ${it.message}" }
            }
        }
        val hooks = value["hooks"]?.let { field ->
            require(field.json is JsonArray && field.items.all { it.string() in hookNames }) { "Plugin hooks contain an unsupported event." }
            field.strings().distinct()
        }.orEmpty()
        if (hooks.isNotEmpty()) {
            val entry = value["entry"]?.string() ?: error("Plugin hooks need a JavaScript entry file.")
            require(entry.endsWith(".js")) { "Plugin hooks need a standalone .js entry file." }
            existing(entry)
        }
        val commandHooks = value["commandHooks"]?.let { field ->
            require(field.json is JsonArray) { "commandHooks must be an array of hooks." }
            field.items.map { hook ->
                val event = hook["event"]?.string()
                val type = hook["type"]?.string() ?: "command"
                val body = hook["command"]?.string() ?: hook["prompt"]?.string()
                require((event in commandHookNames || com.androidharness.app.config.HookEvents.of(event.orEmpty(), hook["source"]?.string().orEmpty()) != null) &&
                    type in hookTypes && !body.isNullOrBlank()) { "A plugin hook needs a supported event, type and command or prompt." }
                "$event: ${hook["matcher"]?.string()?.takeIf(String::isNotBlank)?.let { "[$it] " }.orEmpty()}${if (type == "command") "" else "($type) "}$body"
            }
        }.orEmpty()
        val agents = value["agents"]?.let { field ->
            require(field.json is JsonObject) { "agents must be an object." }
            field.fields.map { (key, agent) ->
                require(agentName.matches(key)) { "Agent names need 1 to 64 letters, digits, '-' or '_': $key" }
                agent["instructions"]?.items.orEmpty().forEach { existing(it.string().orEmpty()) }
                key
            }
        }.orEmpty()
        val mcp = value["mcp"]
        if (mcp != null) {
            val synthetic = "{\"mcp\":${mcp.json}}"
            ConfigValidation.validate(ConfigDocument.parse(synthetic, "plugin MCP", maxBytes = ConfigDocument.MAX_PLUGIN_BYTES), mapOf("plugin MCP" to synthetic))
        }
        val lsp = value["lsp"]?.fields?.keys.orEmpty().toList()
        val bins = paths("bin").onEach { require(componentPath(root, it).isDirectory) { "Plugin bin folder is missing: $it" } }
        val settings = value["settings"]?.fields?.keys.orEmpty().toList()
        require(instructions.isNotEmpty() || skillNames.isNotEmpty() || mcp?.fields?.isNotEmpty() == true || hooks.isNotEmpty() ||
            commandHooks.isNotEmpty() || agents.isNotEmpty() || lsp.isNotEmpty() || bins.isNotEmpty()) {
            "The plugin declares no instructions, skills, agents, MCP servers, language servers or hooks."
        }
        value["notes"]?.items.orEmpty().mapNotNull { it.string() }.forEach { warnings += it }
        val tools = PluginToolDetector.read(root, value)
        val runtimes = (PluginRuntimes.detect(root, value) + tools.flatMap { it.packages }).distinct()
        val needsRuntime = runtimes.isNotEmpty() || mcp?.fields?.values?.any { it["command"] != null } == true || lsp.isNotEmpty()
        if (root.resolve("package.json").isFile) runCatching {
            val pkg = Json.parseToJsonElement(text(root.resolve("package.json"), 16 * 1024 * 1024)).jsonObject
            if (pkg["scripts"]?.jsonObject?.keys?.any { it in setOf("install", "postinstall", "preinstall", "prepare") } == true)
                warnings += "This package declares npm installation scripts. They are not run when the plugin installs."
            val native = com.androidharness.app.tools.mcp.McpFailurePolicy.nativeDependencies(
                (pkg["dependencies"] as? JsonObject)?.keys.orEmpty())
            if (native.isNotEmpty() && mcp?.fields?.isNotEmpty() == true)
                warnings += com.androidharness.app.tools.mcp.McpFailurePolicy.nativeReason(native)
        }
        return PluginContents(name, version, description, instructions, skillNames.sorted(), mcp?.fields?.keys.orEmpty().toList(),
            hooks, needsRuntime, warnings.distinct(), agents.sorted(), commandHooks, value["format"]?.string() ?: "AndroidHarness", runtimes,
            lsp, settings, tools)
    }

    fun digest(root: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        // Runtime-generated folders (node_modules from a first-launch
        // dependency install, caches) never carry bundle content and are
        // skipped at extraction, so they stay out of the digest: otherwise
        // a server installing its own dependencies would poison its plugin.
        root.walkTopDown()
            .onEnter { it == root || it.name !in PluginArchives.SKIPPED }
            .filter { it.isFile }.sortedBy { it.relativeTo(root).invariantSeparatorsPath }.forEach { file ->
            val relative = file.relativeTo(root).invariantSeparatorsPath
            path(root, relative)
            digest.update(relative.toByteArray()); digest.update(0.toByte())
            file.inputStream().use { stream -> val buffer = ByteArray(8192); while (true) {
                val n = stream.read(buffer); if (n < 0) break; digest.update(buffer, 0, n)
            } }
            digest.update(0.toByte())
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/** Linux packages a bundle needs at run time, read from its commands and the scripts its skills ship. */
object PluginRuntimes {
    private val byCommand = mapOf(
        "node" to listOf("nodejs"), "npx" to listOf("nodejs", "npm"), "npm" to listOf("nodejs", "npm"),
        "pnpm" to listOf("nodejs", "npm"), "yarn" to listOf("nodejs", "npm"), "bun" to listOf("nodejs", "npm"), "bunx" to listOf("nodejs", "npm"),
        "tsx" to listOf("nodejs", "npm"), "python" to listOf("python"), "python3" to listOf("python"),
        "pip" to listOf("python", "python-pip"), "pip3" to listOf("python", "python-pip"), "pipx" to listOf("python", "python-pip"),
        "uv" to listOf("python", "uv"), "uvx" to listOf("python", "uv"), "deno" to listOf("deno"), "ruby" to listOf("ruby"),
        "go" to listOf("golang"), "java" to listOf("openjdk-17"), "php" to listOf("php"), "git" to listOf("git"),
        "jq" to listOf("jq"), "curl" to listOf("curl"),
    )
    private val byExtension = mapOf("py" to listOf("python"), "js" to listOf("nodejs"), "cjs" to listOf("nodejs"),
        "mjs" to listOf("nodejs"), "ts" to listOf("nodejs", "npm"), "rb" to listOf("ruby"), "php" to listOf("php"))

    fun forCommand(command: String): List<String> {
        val words = command.trim().split(Regex("\\s+")).filter { it.isNotBlank() && !it.contains('=') }
        val first = words.firstOrNull()?.substringAfterLast('/') ?: return emptyList()
        val direct = byCommand[first].orEmpty()
        val script = words.drop(1).firstNotNullOfOrNull { word -> byExtension[word.substringAfterLast('.', "").lowercase()] }.orEmpty()
        return (direct + script).distinct()
    }
    fun detect(root: File, manifest: com.androidharness.app.config.ConfigValue): List<String> {
        val found = linkedSetOf<String>()
        manifest["mcp"]?.fields?.values.orEmpty().forEach { server ->
            val command = server["command"]
            val words = if (command?.json is JsonArray) command.items.mapNotNull { it.string() } else listOfNotNull(command?.string())
            found += forCommand((words + server["args"]?.items.orEmpty().mapNotNull { it.string() }).joinToString(" "))
        }
        manifest["commandHooks"]?.items.orEmpty().forEach { found += forCommand(it["command"]?.string().orEmpty()) }
        manifest["skills"]?.items.orEmpty().mapNotNull { it.string() }.forEach { dir ->
            runCatching { PluginManifest.skillFolders(root, dir) }.getOrDefault(emptyList()).forEach { skill ->
                skill.walkTopDown().maxDepth(4).filter { it.isFile }.take(2000).forEach { file ->
                    found += byExtension[file.extension.lowercase()].orEmpty()
                }
            }
        }
        return found.toList()
    }
}

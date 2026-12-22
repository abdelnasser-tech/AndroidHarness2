package com.androidharness.app.tools.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Runtime self-heal for already-installed source plugins.
 *
 * Install-time adaptation rewrites a source checkout whose MCP launcher needs
 * a built dist runtime to the published npm package, but only when the bundle
 * declares that form or the origin is npm. Plugins installed before that rule
 * may still carry a guessed registry spec (private-journal-mcp@2.0.2, which
 * 404s) or a local launcher in their manifest, and the manifest cannot be
 * mutated without breaking the plugin digest check. So the same repair runs
 * again at load time, in memory only, before trust hashing: a guessed spec
 * from a GitHub origin becomes the github: form, and a local launcher with a
 * declared published form runs that package through npx.
 */
object McpLaunchRepair {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val packageName = Regex("(@[a-z0-9._-]+/)?[a-z0-9._-]+")
    private val packageVersion = Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?")
    private val githubRepo = Regex("[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9_.-]+")

    data class Result(val config: McpServerConfig, val note: String? = null)

    fun repair(
        config: McpServerConfig,
        pluginRoot: File? = null,
        originKind: String = "",
        originTarget: String = "",
    ): Result {
        if (config.isRemote) return Result(config)
        val root = pluginRoot?.takeIf { it.isDirectory }
            ?: config.pluginRoot.takeIf(String::isNotBlank)?.let(::File)?.takeIf { it.isDirectory }
            ?: listOf("CLAUDE_PLUGIN_ROOT", "PLUGIN_ROOT")
                .firstNotNullOfOrNull { config.env[it] }?.let(::File)?.takeIf { it.isDirectory }
            ?: scriptFile(config)?.let(::pluginRoot)
        var current = if (root == null) config else withRoot(config, root)
        val notes = mutableListOf<String>()

        repairGuessedSpec(current, root, originKind, originTarget)?.let { (repaired, note) ->
            current = repaired
            notes += note
        }

        // A bundle that declares its own published package often pins the
        // version it was written against (rea-agents@7.1.0). When the plugin
        // updates and the bundle is newer than the pin, the pin is stale:
        // running it keeps the old release alive silently, however current
        // the plugin claims to be. Rewrite it to the bundle's own version.
        if (root != null && current.command.substringAfterLast('/') == "npx") {
            val pkg = readJson(root.resolve("package.json"))
            val name = pkg?.get("name")?.jsonPrimitive?.contentOrNull?.takeIf { packageName.matches(it) }
            val version = pkg?.get("version")?.jsonPrimitive?.contentOrNull?.takeIf { packageVersion.matches(it) }
            if (name != null && version != null) {
                val (args, note) = refreshPinnedSpec(current.args, name, version)
                if (note != null) {
                    current = current.copy(args = args)
                    notes += note
                }
            }
        }

        val command = current.command.substringAfterLast('/')
        // npx github:... without -y can hang on an install prompt with no TTY.
        if (command == "npx" && current.args.any { it.startsWith("github:") } && "-y" !in current.args) {
            current = current.copy(args = listOf("-y") + current.args)
            notes += "Added -y so npx does not wait on an install prompt."
        }
        if (command !in setOf("node", "nodejs")) {
            return Result(current, notes.joinToString(" ").takeIf(String::isNotBlank))
        }
        val script = scriptFile(current) ?: return Result(current, notes.joinToString(" ").takeIf(String::isNotBlank))
        val bundle = root ?: pluginRoot(script)
            ?: return Result(current, notes.joinToString(" ").takeIf(String::isNotBlank))
        val pkg = readJson(bundle.resolve("package.json"))
            ?: return Result(current, notes.joinToString(" ").takeIf(String::isNotBlank))
        if (pkg["private"]?.jsonPrimitive?.contentOrNull == "true") {
            return Result(current, notes.joinToString(" ").takeIf(String::isNotBlank))
        }
        val name = pkg["name"]?.jsonPrimitive?.contentOrNull?.takeIf { packageName.matches(it) }
            ?: return Result(current, notes.joinToString(" ").takeIf(String::isNotBlank))
        val version = pkg["version"]?.jsonPrimitive?.contentOrNull?.takeIf { packageVersion.matches(it) }
            ?: return Result(current, notes.joinToString(" ").takeIf(String::isNotBlank))
        val publishedFiles = (pkg["files"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        val hasBin = pkg["bin"] != null
        if ("dist" !in publishedFiles && !hasBin) {
            return Result(current, notes.joinToString(" ").takeIf(String::isNotBlank))
        }
        val scriptMissing = !script.isFile
        val distMissing = "dist" in publishedFiles && !bundle.resolve("dist").isDirectory
        if (!scriptMissing && !distMissing) {
            return Result(current, notes.joinToString(" ").takeIf(String::isNotBlank))
        }
        // Only rewrite when the bundle itself declares the published npx
        // form, or the plugin came from npm. Guessing a registry package
        // breaks plugins that are GitHub-only, such as episodic-memory and
        // private-journal-mcp, which have no published npm package.
        val declaredArgs = declaredNpxArgs(bundle, name)
            ?: if (originKind == "npm") listOf("-y", "$name@$version") else null
            ?: return Result(current, notes.joinToString(" ").takeIf(String::isNotBlank))
        // The declared form may pin the release it was written against;
        // the bundle in hand is the version that should run.
        val (fallbackArgs, pinNote) = refreshPinnedSpec(declaredArgs, name, version)
        pinNote?.let { notes += it }
        val reason = if (scriptMissing) "launcher script is missing" else "source bundle has no built dist runtime"
        notes += "Plugin MCP $reason, so the published $name@$version npm package will run instead."
        return Result(current.copy(command = "npx", args = fallbackArgs), notes.joinToString(" "))
    }

    /**
     * Rewrites a pinned `name@oldVersion` npx spec to [bundleVersion] when
     * the installed bundle is newer than the pin, returning the args and a
     * plain note. A pin at or ahead of the bundle, a bare name, a dist-tag
     * such as `latest`, and other packages' specs are left exactly as
     * declared. Shared by install-time adaptation and load-time repair so
     * an updated plugin never silently keeps running its previous release.
     */
    fun refreshPinnedSpec(args: List<String>, packageName: String, bundleVersion: String): Pair<List<String>, String?> {
        if (!packageVersion.matches(bundleVersion)) return args to null
        var note: String? = null
        val refreshed = args.map { arg ->
            val pin = arg.removePrefix("$packageName@").takeIf { it != arg && packageVersion.matches(it) }
            if (pin != null && compareVersions(bundleVersion, pin) > 0) {
                note = "Updated the pinned $packageName@$pin spec to $packageName@$bundleVersion, " +
                    "the installed plugin's version, so it does not keep running the old release."
                "$packageName@$bundleVersion"
            } else arg
        }
        return refreshed to note
    }

    /** Numeric dotted-version comparison; a release beats its own prereleases. */
    internal fun compareVersions(a: String, b: String): Int {
        fun core(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val x = core(a); val y = core(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val c = (x.getOrNull(i) ?: 0).compareTo(y.getOrNull(i) ?: 0)
            if (c != 0) return c
        }
        val aPre = '-' in a; val bPre = '-' in b
        return when {
            aPre == bPre -> 0
            aPre -> -1
            else -> 1
        }
    }

    /**
     * A stored npx name@version spec that install-time adaptation guessed
     * for a GitHub-origin plugin becomes npx github:owner/repo, unless the
     * bundle itself declares the registry form.
     */
    private fun repairGuessedSpec(
        config: McpServerConfig,
        root: File?,
        originKind: String,
        originTarget: String,
    ): Pair<McpServerConfig, String>? {
        if (root == null || originKind != "github") return null
        val repo = originTarget.removeSuffix(".git").takeIf { githubRepo.matches(it) } ?: return null
        val command = config.command.substringAfterLast('/')
        if (command != "npx") return null
        val pkg = readJson(root.resolve("package.json")) ?: return null
        val name = pkg["name"]?.jsonPrimitive?.contentOrNull?.takeIf { packageName.matches(it) } ?: return null
        val version = pkg["version"]?.jsonPrimitive?.contentOrNull?.takeIf { packageVersion.matches(it) }
        val guessed = config.args.firstOrNull { it == name || (version != null && it == "$name@$version") }
            ?: return null
        // A bare name@version declaration is indistinguishable from the
        // guessed spec itself, including in the generated plugin.json an
        // older install wrote. Only a declared form with anything beyond
        // the bare spec (a subcommand, extra flags) proves the bundle
        // itself chose the registry package.
        val declared = declaredNpxArgs(root, name)
        if (declared != null && declared !in listOf(
                listOf(guessed), listOf("-y", guessed), listOf("--yes", guessed))) return null
        val args = config.args.map { if (it == guessed) "github:$repo" else it }
        val withYes = if ("-y" in args || "--yes" in args) args else listOf("-y") + args
        return config.copy(args = withYes) to
            "Replaced the guessed npm package $guessed with github:$repo, where this plugin actually lives."
    }

    /** The npx form the bundle itself declares for [name], if any. */
    private fun declaredNpxArgs(root: File, name: String): List<String>? {
        val documents = listOf("mcp.json", ".mcp.json", ".claude-plugin/plugin.json",
            ".codex-plugin/plugin.json", ".cursor-plugin/plugin.json",
            "plugin.original.json", "plugin.json")
        for (path in documents) {
            val doc = readJson(root.resolve(path)) ?: continue
            val servers = (doc["mcpServers"] as? JsonObject) ?: (doc["servers"] as? JsonObject)
                ?: (doc["mcp"] as? JsonObject) ?: continue
            for (value in servers.values) {
                val server = value as? JsonObject ?: continue
                if (server["command"]?.jsonPrimitive?.contentOrNull != "npx") continue
                val args = (server["args"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    ?: continue
                if (args.any { it == name || it.startsWith("$name@") }) {
                    return if ("-y" in args || "--yes" in args) args else listOf("-y") + args
                }
            }
        }
        return null
    }

    /** Plugin root env, the way hooks already receive it. */
    private fun withRoot(config: McpServerConfig, root: File): McpServerConfig {
        val env = config.env.toMutableMap()
        env.putIfAbsent("CLAUDE_PLUGIN_ROOT", root.absolutePath)
        env.putIfAbsent("PLUGIN_ROOT", root.absolutePath)
        return config.copy(env = env, pluginRoot = root.absolutePath)
    }

    /** The plugin folder a config belongs to, when it can be derived. */
    fun rootOf(config: McpServerConfig): File? =
        config.pluginRoot.takeIf(String::isNotBlank)?.let(::File)?.takeIf { it.isDirectory }
            ?: listOf("CLAUDE_PLUGIN_ROOT", "PLUGIN_ROOT")
                .firstNotNullOfOrNull { config.env[it] }?.let(::File)?.takeIf { it.isDirectory }
            ?: scriptFile(config)?.let(::pluginRoot)

    /**
     * A plain unsupported reason when the plugin bundle's own dependencies
     * include a native package with no Android build and it is not already
     * installed, so the server is never spawned into a doomed install.
     */
    fun unsupportedReason(config: McpServerConfig): String? {
        if (config.isRemote) return null
        val root = rootOf(config) ?: return null
        val pkg = readJson(root.resolve("package.json")) ?: return null
        val deps = (pkg["dependencies"] as? JsonObject)?.keys.orEmpty()
        val native = McpFailurePolicy.nativeDependencies(deps)
        if (native.isEmpty()) return null
        // Only judge servers that run this bundle's own code or package.
        val name = pkg["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val ownServer = scriptFile(config)?.let { pluginRoot(it) == root } == true ||
            config.args.any { it == name || it.startsWith("$name@") || it.startsWith("github:") }
        if (!ownServer) return null
        val installed = native.all { nativeInstalled(root, it) }
        return if (installed) null else McpFailurePolicy.nativeReason(native)
    }

    /**
     * True only when a loadable native binary is actually present. A
     * failed install still leaves node_modules/sharp behind (the JS half
     * extracted, the platform binary missing), and treating that folder
     * as installed spawned private-journal-mcp into the same sharp
     * failure on every message instead of classifying it unsupported.
     */
    internal fun nativeInstalled(root: File, dependency: String): Boolean {
        val candidates = if (dependency == "sharp") {
            listOf(root.resolve("node_modules/sharp")) +
                root.resolve("node_modules/@img").listFiles()
                    .orEmpty().filter { it.name.startsWith("sharp-") }
        } else listOf(root.resolve("node_modules/$dependency"))
        return candidates.any { dir ->
            dir.isDirectory && dir.walkTopDown().maxDepth(4)
                .any { it.isFile && it.name.endsWith(".node") }
        }
    }

    /** True when a node launcher will install dependencies on first launch. */
    fun needsInstall(config: McpServerConfig): Boolean {
        if (config.isRemote || config.command.substringAfterLast('/') !in setOf("node", "nodejs")) return false
        val script = scriptFile(config) ?: return false
        val root = pluginRoot(script) ?: rootOf(config) ?: return false
        val pkg = readJson(root.resolve("package.json")) ?: return false
        val deps = (pkg["dependencies"] as? JsonObject)?.keys.orEmpty()
        return deps.isNotEmpty() && !root.resolve("node_modules").isDirectory
    }

    private fun scriptFile(config: McpServerConfig): File? {
        if (config.command.substringAfterLast('/') !in setOf("node", "nodejs")) return null
        val scriptArg = config.args.firstOrNull {
            it.endsWith(".mjs") || it.endsWith(".js") || it.endsWith(".cjs")
        } ?: return null
        return File(scriptArg).takeIf { it.isAbsolute }
    }

    /** Walks up from the launcher script to the folder holding package.json and plugin.json. */
    private fun pluginRoot(script: File): File? {
        var dir = script.parentFile
        repeat(6) {
            val current = dir ?: return null
            if (current.resolve("package.json").isFile &&
                (current.resolve("plugin.json").isFile || current.resolve(".claude-plugin/plugin.json").isFile)
            ) return current
            dir = current.parentFile
        }
        return null
    }

    private fun readJson(file: File): JsonObject? = runCatching {
        if (!file.isFile || file.length() > 1_000_000) return null
        json.parseToJsonElement(file.readText()).jsonObject
    }.getOrNull()
}

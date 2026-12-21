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
 * a built dist runtime to the published npm package. Plugins installed before
 * that repair existed still carry the local launcher in their manifest, and
 * the manifest cannot be mutated without breaking the plugin digest check.
 * So the same repair runs again at launch time, in memory only: when a node
 * launcher inside a plugin folder cannot run because the script, the built
 * dist, or node_modules dependencies are missing, and the folder's
 * package.json names a published package, run that package through npx.
 */
object McpLaunchRepair {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val packageName = Regex("(@[a-z0-9._-]+/)?[a-z0-9._-]+")
    private val packageVersion = Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?")

    data class Result(val config: McpServerConfig, val note: String? = null)

    fun repair(config: McpServerConfig): Result {
        if (config.isRemote) return Result(config)
        val command = config.command.substringAfterLast('/')
        // npx github:... without -y can hang on an install prompt with no TTY.
        if (command == "npx" && config.args.any { it.startsWith("github:") } && "-y" !in config.args) {
            return Result(config.copy(args = listOf("-y") + config.args),
                "Added -y so npx does not wait on an install prompt.")
        }
        if (command !in setOf("node", "nodejs")) return Result(config)
        val scriptArg = config.args.firstOrNull { it.endsWith(".mjs") || it.endsWith(".js") || it.endsWith(".cjs") }
            ?: return Result(config)
        val script = File(scriptArg)
        if (!script.isAbsolute) return Result(config)
        val root = pluginRoot(script) ?: return Result(config)
        val pkg = readJson(root.resolve("package.json")) ?: return Result(config)
        if (pkg["private"]?.jsonPrimitive?.contentOrNull == "true") return Result(config)
        val name = pkg["name"]?.jsonPrimitive?.contentOrNull?.takeIf { packageName.matches(it) }
            ?: return Result(config)
        val version = pkg["version"]?.jsonPrimitive?.contentOrNull?.takeIf { packageVersion.matches(it) }
            ?: return Result(config)
        val publishedFiles = (pkg["files"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        val hasBin = pkg["bin"] != null
        if ("dist" !in publishedFiles && !hasBin) return Result(config)

        val scriptMissing = !script.isFile
        val distMissing = "dist" in publishedFiles && !root.resolve("dist").isDirectory
        val deps = (pkg["dependencies"] as? JsonObject)?.keys.orEmpty()
        val depsMissing = deps.isNotEmpty() && !root.resolve("node_modules").isDirectory
        if (!scriptMissing && !distMissing) return Result(config)

        // Only rewrite when the bundle itself declares the published npx
        // form in mcp.json. Guessing a registry package breaks plugins
        // that are GitHub-only, such as episodic-memory and
        // private-journal-mcp, which have no published npm package.
        val fallbackArgs = fallbackArgs(root, name) ?: return Result(config)
        val reason = when {
            scriptMissing -> "launcher script is missing"
            distMissing -> "source bundle has no built dist runtime"
            else -> "source bundle has no built dist runtime"
        }
        return Result(
            config.copy(command = "npx", args = fallbackArgs),
            "Plugin MCP $reason, so the published $name@$version npm package will run instead.",
        )
    }

    /** True when a node launcher will install dependencies on first launch. */
    fun needsInstall(config: McpServerConfig): Boolean {
        if (config.isRemote || config.command.substringAfterLast('/') !in setOf("node", "nodejs")) return false
        val scriptArg = config.args.firstOrNull { it.endsWith(".mjs") || it.endsWith(".js") || it.endsWith(".cjs") } ?: return false
        val script = File(scriptArg)
        if (!script.isAbsolute) return false
        val root = pluginRoot(script) ?: return false
        val pkg = readJson(root.resolve("package.json")) ?: return false
        val deps = (pkg["dependencies"] as? JsonObject)?.keys.orEmpty()
        return deps.isNotEmpty() && !root.resolve("node_modules").isDirectory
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

    private fun fallbackArgs(root: File, packageName: String): List<String>? {
        val doc = readJson(root.resolve("mcp.json")) ?: readJson(root.resolve(".mcp.json")) ?: return null
        val servers = (doc["mcpServers"] as? JsonObject) ?: return null
        for (value in servers.values) {
            val server = value as? JsonObject ?: continue
            if (server["command"]?.jsonPrimitive?.contentOrNull != "npx") continue
            val args = (server["args"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: continue
            if (args.any { it == packageName || it.startsWith("$packageName@") }) return args
        }
        return null
    }

    private fun readJson(file: File): JsonObject? = runCatching {
        if (!file.isFile || file.length() > 1_000_000) return null
        json.parseToJsonElement(file.readText()).jsonObject
    }.getOrNull()
}

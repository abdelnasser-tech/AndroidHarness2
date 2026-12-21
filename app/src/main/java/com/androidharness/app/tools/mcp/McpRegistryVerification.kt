package com.androidharness.app.tools.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Verifies that an npx registry spec names a package that exists, before
 * the server is spawned into a long npx install that ends in a registry
 * 404. Only a definitive 404 from the public registry classifies the
 * server unsupported, the same classification an npm 404 already gets
 * after the fact in [McpFailurePolicy]. Every other outcome, including
 * no network, a timeout, or a registry error, proceeds with the normal
 * connect attempt: this lookup must never block a server that would
 * have worked.
 *
 * Skipped entirely when the config names its own registry (args, env, or
 * a plugin .npmrc), because a private-registry package legitimately
 * 404s on the public registry. GitHub, git, URL, and local-path specs
 * are not registry specs and are never looked up.
 */
object McpRegistryVerification {
    enum class Result { EXISTS, MISSING, UNKNOWN }

    private const val REGISTRY = "https://registry.npmjs.org"
    private const val TIMEOUT_MS = 3_000L

    // Package name to definitive result. UNKNOWN is never cached, so a
    // transient network failure rechecks on the next attempt.
    private val cache = ConcurrentHashMap<String, Result>()

    private val packageName = Regex("(@[a-z0-9._-]+/)?[a-z0-9._-]+")

    /**
     * The registry package name in an npx spec, or null when the spec is
     * not a plain registry name. Handles name, name@version, name@tag,
     * @scope/name and @scope/name@version.
     */
    fun packageNameFromSpec(spec: String): String? {
        val trimmed = spec.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("-") || trimmed.startsWith(".") ||
            trimmed.startsWith("/") || trimmed.contains("://") || trimmed.contains(':') ||
            trimmed.contains('\\') || trimmed.endsWith(".tgz")
        ) return null
        val name = if (trimmed.startsWith("@")) {
            val slash = trimmed.indexOf('/')
            if (slash < 0) return null
            val rest = trimmed.substring(slash + 1)
            "@" + trimmed.substring(1, slash) + "/" + rest.substringBefore('@')
        } else {
            trimmed.substringBefore('@')
        }
        return name.takeIf { packageName.matches(it) }
    }

    /** The npx registry spec in [config], or null when verification does not apply. */
    fun registrySpec(config: McpServerConfig): String? {
        if (config.isRemote) return null
        val command = config.command.substringAfterLast('/').lowercase()
        if (command !in setOf("npx", "bunx")) return null
        if (config.args.any { it == "--registry" || it.startsWith("--registry=") }) return null
        if (config.env.keys.any { it.equals("npm_config_registry", ignoreCase = true) }) return null
        val root = McpLaunchRepair.rootOf(config)
        if (root != null && declaresRegistry(root.resolve(".npmrc"))) return null
        // First non-flag argument is the package spec; npx flags that take
        // a value (--package, -p) name the package explicitly.
        val args = config.args
        for ((index, arg) in args.withIndex()) {
            when {
                arg == "--package" || arg == "-p" ->
                    return args.getOrNull(index + 1)?.let(::packageNameFromSpec)
                arg.startsWith("--package=") ->
                    return packageNameFromSpec(arg.removePrefix("--package="))
                arg.startsWith("-") -> Unit
                else -> return packageNameFromSpec(arg)
            }
        }
        return null
    }

    private fun declaresRegistry(npmrc: File): Boolean = runCatching {
        npmrc.isFile && npmrc.readLines().any { line ->
            val clean = line.substringBefore('#').trim()
            clean.startsWith("registry=") || clean.contains(":registry=")
        }
    }.getOrDefault(false)

    /**
     * Plain unsupported reason when [config] names a registry package
     * that definitively does not exist, or null to proceed. [fetch] is
     * injectable for tests; it returns the HTTP status for a package.
     */
    suspend fun unsupportedReason(
        config: McpServerConfig,
        fetch: suspend (String) -> Int = ::fetchStatus,
    ): String? {
        val name = registrySpec(config) ?: return null
        return if (verify(name, fetch) == Result.MISSING) {
            "Unsupported: the npm package $name does not exist in the registry (404). " +
                "It will not be retried automatically. Reinstall the plugin to pick up a corrected source."
        } else null
    }

    suspend fun verify(name: String, fetch: suspend (String) -> Int = ::fetchStatus): Result {
        cache[name]?.let { return it }
        val status = withTimeoutOrNull(TIMEOUT_MS) {
            try {
                fetch(name)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        val result = when (status) {
            200 -> Result.EXISTS
            404 -> Result.MISSING
            else -> Result.UNKNOWN
        }
        if (result != Result.UNKNOWN) cache[name] = result
        return result
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    private suspend fun fetchStatus(name: String): Int = withContext(Dispatchers.IO) {
        // Scoped names need the slash encoded for the registry document.
        val encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        val request = Request.Builder()
            .url("$REGISTRY/$encoded")
            .head()
            .header("Accept", "application/json")
            .build()
        client.newCall(request).execute().use { it.code }
    }

    internal fun clearCacheForTest() = cache.clear()
}

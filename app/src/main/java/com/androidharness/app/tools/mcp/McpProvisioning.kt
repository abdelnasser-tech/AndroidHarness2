package com.androidharness.app.tools.mcp

/**
 * How an MCP server's package is fetched the first time it starts, and how
 * a provisioning failure reads to a person.
 *
 * npm 12 refuses to fetch packages from Git unless the install opts in
 * (`allow-git` defaults to `none`, error EALLOWGIT). A plugin server the
 * user installed and approved whose launch form is `npx -y github:owner/repo`
 * is exactly that opt-in, scoped to the one server process: the env below
 * allows the Git spec named on its own command line (`root`), not Git
 * dependencies deeper in its tree (`all`). An explicit value in the
 * server's own env always wins, including `none`.
 */
object McpProvisioning {

    const val ALLOW_GIT_ENV = "npm_config_allow_git"

    /** Package runners that fetch through npm and so honour npm config env. */
    private val npmRunners = setOf("npx", "npm", "pnpm", "yarn", "bunx", "bun")

    /**
     * The Git package spec on [config]'s command line, if any:
     * `github:owner/repo`, `gitlab:`/`bitbucket:` forms, `git+https://…`,
     * `git://…`, `git@host:owner/repo`, or a plain github.com repo URL.
     */
    fun gitSpec(config: McpServerConfig): String? {
        if (config.isRemote) return null
        if (config.command.substringAfterLast('/').lowercase() !in npmRunners) return null
        return config.args.firstOrNull { isGitSpec(it) }
    }

    fun isGitSpec(arg: String): Boolean {
        val value = arg.trim().trim('"', '\'')
        val lower = value.lowercase()
        return lower.startsWith("github:") || lower.startsWith("gitlab:") ||
            lower.startsWith("bitbucket:") || lower.startsWith("git+") ||
            lower.startsWith("git://") || lower.startsWith("git@") ||
            Regex("(?i)^https?://github\\.com/[^/\\s]+/[^/\\s#]+?(\\.git)?(#.*)?$").matches(value)
    }

    /**
     * Env to add when spawning [config] so npm may fetch its Git spec.
     * Empty when there is no Git spec, or when the server config already
     * sets the npm option itself in any spelling.
     */
    fun envFor(config: McpServerConfig): Map<String, String> {
        if (gitSpec(config) == null) return emptyMap()
        val alreadySet = config.env.keys.any {
            it.equals(ALLOW_GIT_ENV, ignoreCase = true) ||
                it.equals("npm_config_allow-git", ignoreCase = true)
        }
        return if (alreadySet) emptyMap() else mapOf(ALLOW_GIT_ENV to "root")
    }

    /**
     * The name a person should see: the workspace connection identity
     * (`private-journal_ws_0123456789ab`) is an internal key, never a
     * server name to print in an error.
     */
    fun displayName(name: String): String =
        name.replace(Regex("_ws_[0-9a-f]{12}$"), "")

    /** True for a plugin server installed globally, not defined by the project. */
    fun isGlobalSource(source: String): Boolean =
        source.startsWith("Managed/Global/") || source.startsWith("Global/")

    /**
     * A provisioning failure in plain words: no mangled connection id, no
     * npm debug-log path, no pipe-joined stderr dump. The meaningful npm
     * lines survive, minus the log pointer.
     */
    fun humanError(message: String?): String {
        val text = message.orEmpty().trim()
        if (text.isBlank()) return "The server could not start."
        val lower = text.lowercase()
        if ("eallowgit" in lower) {
            val spec = Regex("(?i)refusing to fetch\\s+\"?([^\"\\s|]+)").find(text)
                ?.groupValues?.get(1)?.trimEnd('.', ',')
            val named = spec?.let { " ($it)" }.orEmpty()
            return if ("non-root" in lower) {
                "npm refused to download a Git dependency of this server$named. " +
                    "Only the server package itself may come from Git; a dependency that " +
                    "also needs Git cannot be installed automatically."
            } else {
                "npm refused to download this server from Git$named. " +
                    "Git downloads are allowed for plugin MCP servers now; retry the server, " +
                    "and reinstall the plugin if this message persists."
            }
        }
        if ("fatal:" in lower || "exit code 128" in lower) {
            val fatal = Regex("(?i)fatal:\\s*([^|\\n]+)").find(text)?.groupValues?.get(1)?.trim()
            val reason = when {
                fatal == null -> null
                "dubious ownership" in fatal.lowercase() ->
                    "git refused the download folder because it is owned by a different user. " +
                        "Clear the npm cache in Settings, Terminal and environment, then retry."
                "authentication failed" in fatal.lowercase() || "could not read username" in fatal.lowercase() ->
                    "git could not sign in to download this server. The repository may be private, " +
                        "or the saved GitHub sign-in no longer works; sign in again in Settings, then retry."
                "could not resolve host" in fatal.lowercase() || "failed to connect" in fatal.lowercase() ->
                    "git could not reach the download host. Check the connection, then retry."
                "permission denied" in fatal.lowercase() ->
                    "git could not write its download cache ($fatal). " +
                        "Clear the npm cache in Settings, Terminal and environment, then retry."
                "remote helper" in fatal.lowercase() ->
                    "the Linux environment's git is incomplete ($fatal). " +
                        "Reinstall or update it in Settings, Terminal and environment, then retry."
                else -> "git could not download this server: $fatal"
            }
            if (reason != null) return reason.take(500)
            return "git could not download this server (exit code 128) and gave no reason. " +
                "Update the Linux environment in Settings, Terminal and environment, then retry."
        }
        if ("eallowremote" in lower) {
            return "npm refused to download this server from a URL. " +
                "URL downloads are not allowed automatically; reinstall the plugin from its " +
                "registry or GitHub source instead."
        }
        val cleaned = text
            .replace(Regex("\\b([A-Za-z0-9][A-Za-z0-9_-]*)_ws_[0-9a-f]{12}\\b"), "$1")
            .split(Regex("\\s*\\|\\s*|\\n"))
            .map { it.trim() }
            .filter { line ->
                line.isNotBlank() &&
                    !line.contains("complete log of this run", ignoreCase = true) &&
                    !Regex("(?i)(debug|error)-\\d+\\.log\\b").containsMatchIn(line) &&
                    !Regex("(?i)^npm (error|err!)\\s*$").matches(line)
            }
            .map { line ->
                line.replace(Regex("(?i)^npm (error|err!)\\s+"), "")
                    .replace(Regex("(?i)\\s*[-–—]?\\s*a complete log.*$"), "")
                    .trim()
            }
            .filter { it.isNotBlank() }
            .distinct()
        val joined = cleaned.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        return joined.takeIf { it.isNotBlank() }?.take(500) ?: "The server could not start."
    }
}

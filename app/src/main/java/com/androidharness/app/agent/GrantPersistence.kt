package com.androidharness.app.agent

import android.content.Context
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** Where "Always" approvals live between runs: workspace path to the keys approved there. */
internal interface GrantPersistence {
    fun load(): Map<String, Set<String>>
    fun save(grants: Map<String, Set<String>>)
}

/** Plain app-private preferences. Grants are not secrets, and they stay out of settings backups on purpose. */
internal class PrefsGrantPersistence(private val context: Context) : GrantPersistence {
    private val serializer = MapSerializer(String.serializer(), SetSerializer(String.serializer()))
    private val prefs get() = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun load(): Map<String, Set<String>> {
        val raw = runCatching { prefs.getString(KEY, null) }.getOrNull() ?: return emptyMap()
        return runCatching { Json.decodeFromString(serializer, raw) }.getOrDefault(emptyMap())
    }

    override fun save(grants: Map<String, Set<String>>) {
        runCatching { prefs.edit().putString(KEY, Json.encodeToString(serializer, grants)).apply() }
    }

    private companion object {
        const val FILE = "remembered_grants"
        const val KEY = "grants"
    }
}

/**
 * Decides which approvals may outlive the run that granted them. Anything that
 * installs software, publishes work, or hands the agent an open-ended command
 * has to be approved again, so "Always" never turns into a blank check.
 */
internal object GrantPolicy {
    private val neverSaved = setOf(
        "pkg_install", "android_sdk_install", "device_owner_shell", "github_create_pull_request", "git_push",
        "automation_create", "automation_manage",
        // Network calls are approved per exact request, never as a standing
        // grant: remembering the tool would pre-approve a different URL,
        // method, headers or body (and the GitHub token riding on it).
        "http_request", "web_fetch", "browser_read",
    )

    private val workspacePrefix = Regex("^workspace:[^:]+:")

    fun canSave(key: String): Boolean {
        if (key.startsWith("config:") || key.startsWith("app_settings:") || key.startsWith(EXPENSIVE_FALLBACK_KEY)) return false
        if ("#once:" in key) return false
        val base = key.replace(workspacePrefix, "")
        if (base.isBlank() || base in neverSaved || base.startsWith(PHONE_CONTROL_KEY)) return false
        val hash = base.indexOf('#')
        if (hash < 0) {
            // Mutating tools (file writes/deletes, browser actions, MCP)
            // are remembered by exact arguments only; a legacy name-only
            // grant for one is dropped on load and re-asked once.
            return !com.androidharness.app.tools.ExactArgumentGrants.requiresExactArguments(base)
        }
        val tool = base.substring(0, hash)
        if (tool in neverSaved) return false
        // Shell grants carry backend + cwd + the exact command; savable
        // only in the current format and only when the command itself is
        // grantable (single plain command, not open-ended). Legacy
        // `shell#<command>` keys (no backend/cwd) are dropped on load.
        if (com.androidharness.app.tools.ShellPolicy.isShellTool(tool)) {
            val command = com.androidharness.app.tools.ShellPolicy.grantCommandOfKey(base.substring(hash + 1))
            return command != null &&
                com.androidharness.app.tools.ShellPolicy.isGrantableCommand(command)
        }
        if (com.androidharness.app.tools.ExactArgumentGrants.requiresExactArguments(tool)) {
            return com.androidharness.app.tools.ExactArgumentGrants.isExactKey(tool, base)
        }
        return true
    }
}

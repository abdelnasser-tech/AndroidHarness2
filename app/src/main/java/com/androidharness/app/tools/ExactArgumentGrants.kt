package com.androidharness.app.tools

import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * "Always allow" for mutating tools binds the exact arguments, not just the
 * tool name. Remembering one `delete_file` (or one MCP `send_message`) must
 * never pre-approve the same tool with different, possibly prompt-injected,
 * arguments. The key is a SHA-256 of the canonical JSON arguments (object
 * keys sorted recursively, array order preserved), so file contents and
 * message bodies are bound without being stored in the grant itself.
 *
 * Read-only tools keep the historical name-only grant; network tools keep
 * their stricter `once:` exact-call keys (see [NetCallPolicy]).
 */
internal object ExactArgumentGrants {
    private val exactTools = setOf(
        // Workspace file mutation (edit_file/multi_edit are the edit
        // equivalents of write_file/apply_patch).
        "write_file", "edit_file", "multi_edit", "apply_patch",
        "delete_file", "move_file", "create_dir", "file_restore",
        "copy_protected_file",
        // Other state-changing tools: a remembered approval for one
        // commit/checkout/memory/settings/reminder must not cover the next
        // one with different arguments.
        "bg_kill", "git_commit", "git_branch_manage", "git_checkout",
        "git_pull", "memory_write", "remember", "todo_write",
        "skill_manage", "app_settings_change", "app_plugins",
        "reminder_set", "reminder_cancel", "alarm_set", "timer_set",
        "create_artifact", "codegraph_sync", "subagent_stop",
        // Publishing/installing/scheduling: GrantPolicy never saves these,
        // but a for-this-run approval must still bind the exact call —
        // approving one push/PR/install/automation must not pre-approve
        // the next one with different arguments in the same run.
        "git_push", "github_create_pull_request",
        "automation_create", "automation_manage",
        "pkg_install", "android_sdk_install",
        // Browser actions: clicking/typing/navigating/evaluating acts on
        // whatever page is loaded, so the target is part of the approval.
        "browser_navigate", "browser_click", "browser_type", "browser_scroll",
        "browser_eval", "browser_back", "browser_forward", "browser_refresh",
        "browser_open_external",
    )

    fun requiresExactArguments(tool: String): Boolean =
        // jadx_* are dynamic MCP-style tools (load_apk takes a path);
        // name-only would be a standing grant for any arguments.
        tool in exactTools || tool.startsWith("mcp__") || tool.startsWith("jadx_")

    fun grantKey(tool: String, args: JsonObject, binding: String? = null): String {
        val canonical = buildString {
            append(tool).append('\n')
            // Endpoint/config identity for dynamic tools (MCP): the same
            // server+tool name reconfigured to a different endpoint is a
            // different approval. Null keeps legacy canonical bytes, so
            // non-MCP exact keys are unchanged; bound MCP keys differ from
            // every pre-binding key, which therefore never match again.
            if (binding != null) append("binding:").append(binding).append('\n')
            appendCanonical(args)
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
        return "$tool#args:" + digest.joinToString("") { "%02x".format(it) }
    }

    /** True only for a well-formed exact-arguments key for [tool]. */
    fun isExactKey(tool: String, key: String): Boolean {
        val prefix = "$tool#args:"
        if (!key.startsWith(prefix)) return false
        val digest = key.substring(prefix.length)
        return digest.length == 64 && digest.all { it in '0'..'9' || it in 'a'..'f' }
    }

    private fun StringBuilder.appendCanonical(element: JsonElement) {
        when (element) {
            is JsonObject -> {
                append('{')
                element.entries.sortedBy { it.key }.forEachIndexed { index, (key, value) ->
                    if (index > 0) append(',')
                    // JsonPrimitive.toString() is the quoted/escaped form.
                    append(kotlinx.serialization.json.JsonPrimitive(key).toString())
                    append(':')
                    appendCanonical(value)
                }
                append('}')
            }
            is JsonArray -> {
                append('[')
                element.forEachIndexed { index, value ->
                    if (index > 0) append(',')
                    appendCanonical(value)
                }
                append(']')
            }
            else -> append(element.toString())
        }
    }
}

package com.androidharness.app.agent

import com.androidharness.app.tools.ToolResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Compatibility name; deterministic failures now allow two executions, then block. */
internal fun immutableToolFailureHint(result: ToolResult): String? = deterministicToolFailureHint(result)

/**
 * A model that keeps sending `{}` to a tool with required parameters copies that
 * from its own history. Prefixed to the tool's own failure so the model learns which
 * fields to send; some tools accept `{}` despite their schema, so this never blocks.
 */
internal fun emptyArgumentsHint(toolName: String, argumentsJson: String, schema: JsonObject): String? {
    val args = argumentsJson.trim()
    val empty = args.isEmpty() || runCatching { (Json.parseToJsonElement(args) as? JsonObject)?.isEmpty() }.getOrNull() == true
    if (!empty) return null
    val required = (schema["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) }
    if (required.isNullOrEmpty()) return null
    return "$toolName received empty arguments ({}). " +
        "Put the values inside the call's arguments object, for example {\"${required.first()}\": ...}. " +
        "Required: ${required.joinToString(", ")}."
}

/** Stable, content-free class for diagnostics and deterministic-failure matching. */
internal fun toolErrorClass(result: ToolResult): String? {
    if (result.ok) return null
    // Structured code wins: prepended hints/labels cannot break it.
    result.error?.code?.takeIf { it.isNotBlank() }?.let { return it }
    val text = result.output.trimStart()
    return when {
        text.startsWith("Image file, not text:", true) -> "image_text_read"
        text.startsWith("Binary file, not text:", true) ||
            text.contains("binary file (not text)", true) -> "binary_text_read"
        text.startsWith("Missing required argument:", true) -> "missing_argument"
        text.startsWith("Invalid tool arguments:", true) ||
            text.startsWith("Invalid glob pattern:", true) -> "invalid_arguments"
        text.startsWith("Unknown tool:", true) -> "unknown_tool"
        text.contains("is not available to subagents", true) ||
            text.contains("is not available to a read-only subagent", true) -> "subagent_unavailable"
        text.startsWith("Blocked unchanged retry:", true) ||
            text.startsWith("Loop breaker:", true) -> "loop_breaker"
        // Before not_found: the protected-path message says the file may
        // well exist ("does not mean it does not exist"), and routing the
        // model to list/search/create for it is the wrong recovery.
        text.startsWith("Protected path", true) -> "protected_path"
        // Before permission_denied: a user denial must never be routed
        // around with an alternate tool or access level.
        text.startsWith("The user denied permission", true) -> "user_denied"
        // Anchored to producers: bare contains let shell stderr (and
        // the protected-path wording) impersonate not_found.
        Regex("^(File|Directory|Path|Image file|Source|cwd) does not exist:",
            RegexOption.IGNORE_CASE).containsMatchIn(text) ||
            text.contains("That file or folder does not exist", true) -> "not_found"
        text.startsWith("Unsupported image format:", true) -> "unsupported_image"
        text.startsWith("Not a file:", true) -> "not_a_file"
        text.startsWith("Not a directory:", true) -> "not_a_directory"
        text.contains("permission denied", true) || text.contains("denied permission", true) ||
            text.contains("operation not permitted", true) ||
            text.contains("access denied", true) ||
            text.contains("access was denied", true) -> "permission_denied"
        text.contains("timed out", true) || text.contains("timeout", true) -> "timeout"
        text.contains("dns", true) || text.contains("unknownhost", true) -> "dns"
        text.contains("Could not connect", true) -> "connect"
        text.contains("secure connection failed", true) -> "ssl"
        text.contains("read/write problem", true) -> "io"
        else -> "tool_error"
    }
}

/** Path named by a "… does not exist: <path>" / "Not a file: <path>" first line. */
private fun namedPath(result: ToolResult): String? {
    val first = result.output.trimStart().lineSequence().firstOrNull()?.trim().orEmpty()
    val path = first.substringAfter(": ", "").trim().trim('"')
    return path.takeIf { it.isNotEmpty() && it.length <= 300 && !it.contains(' ') }
}

private fun parentOf(path: String): String =
    path.trimEnd('/').substringBeforeLast('/', "").ifEmpty { "." }

private fun baseOf(path: String): String = path.trimEnd('/').substringAfterLast('/')

/**
 * Actionable recovery per deterministic error class, injected into the
 * FIRST failure (see [withRecoveryHint]) and repeated by the loop
 * breaker, so the model self-corrects in the same turn instead of
 * retrying identically, deferring the fix to a later turn, or
 * dead-ending the user. On device the model called
 * file_info(pass-diag/counts.py) repeatedly knowing the file was
 * deleted, ate three loop-breaker blocks, retried the identical call
 * again, and deferred file_restore to the next turn: the old hint
 * ("Verify the path or create the missing item first") never named
 * file_history/file_restore, the correct tools for a deleted file.
 * Every hint therefore names the concrete next tool call(s) and
 * forbids deferring.
 */
internal fun deterministicToolFailureHint(result: ToolResult): String? {
    if (result.ok) return null
    val text = result.output.trimStart()
    val path = namedPath(result)
    val shown = path?.let { " ($it)" }.orEmpty()
    return when (toolErrorClass(result)) {
        "image_text_read" ->
            "Recovery, now in this turn: use the attached image already in context, or call read_image for vision. " +
                "Do not retry the text reader and do not defer this to a later turn."
        "binary_text_read" ->
            "Recovery, now in this turn: call file_info for metadata or a format-specific tool for contents; " +
                "if it is an image, call read_image. Do not retry unchanged and do not defer this to a later turn."
        "missing_argument" ->
            "Recovery, now in this turn: the error names the missing field. Re-issue the call in this turn with that " +
                "field supplied inside the arguments object, using the exact field name and type from the tool schema. " +
                "Do not resend the same arguments and do not defer this to a later turn."
        "invalid_arguments" ->
            "Recovery, now in this turn: fix the malformed argument the error names (JSON syntax, type, or glob " +
                "brackets/braces/escapes) and re-issue the corrected call in this turn. Do not resend the same " +
                "arguments and do not defer this to a later turn."
        "unknown_tool" ->
            "Recovery, now in this turn: that tool name does not exist; do not invent names. Pick the exact name " +
                "from the available tools, or call tool_search to load the deferred tool's schema, then call it in " +
                "this turn; do not defer this to a later turn."
        "subagent_unavailable" ->
            "Recovery, now in this turn: that tool cannot run inside a subagent. Use an available tool, " +
                "or report the need to the parent. Do not retry unchanged and do not defer this to a later turn."
        "protected_path" ->
            "Recovery, now in this turn: file tools run as the app UID and cannot stat or read this path; that does " +
                "not mean it is missing, so do not list/search/create it. Call copy_protected_file to copy it into " +
                "the workspace through the root route, or shell with access=\"root\", then parse the workspace copy. " +
                "Do not defer this to a later turn."
        "user_denied" ->
            "The user denied this call. Do not retry it and do not route around the denial with another tool or " +
                "access level. Continue in this turn with work that does not need it, or explain plainly what is " +
                "blocked and why."
        "not_found" -> {
            val parent = path?.let(::parentOf) ?: "the parent directory"
            val base = path?.let(::baseOf)?.takeIf(String::isNotBlank)
            "Recovery, now in this turn — do not defer this to a later turn and do not end the turn on it: " +
                "the target$shown is missing, so repeating this call cannot succeed until state changes. " +
                "1) list_dir(path=\"$parent\") to see the actual names (typo, case, or moved file). " +
                (if (base != null) "2) search_files(pattern=\"**/$base\") if it may have moved or been renamed. " else
                    "2) search_files for the file name if it may have moved or been renamed. ") +
                "3) If the file was deleted or existed earlier in this chat, recover it now with " +
                "file_restore(path=\"<path>\", version=\"latest\") for the newest restorable version, or " +
                "file_history(path=\"<path>\") first to choose an older one — not file_info/read_file on the missing path. " +
                "4) If it is supposed to be new, create it (create_dir for a directory, write_file for a file). " +
                "Then retry the corrected call once the state has actually changed."
        }
        "not_a_file" ->
            "Recovery, now in this turn: the path$shown is a directory, not a file. list_dir it to see its entries, " +
                "then target the file inside it. Do not retry unchanged and do not defer this to a later turn."
        "not_a_directory" ->
            "Recovery, now in this turn: the path$shown is a file, not a directory. file_info it, or list_dir its " +
                "parent (${path?.let(::parentOf) ?: "the parent directory"}) to find the directory you meant. " +
                "Do not retry unchanged and do not defer this to a later turn."
        "unsupported_image" ->
            "Recovery, now in this turn: convert the image or use a supported image route (read_image). " +
                "Do not retry unchanged and do not defer this to a later turn."
        // Anchored only: shell stderr mentioning permission is not a
        // deterministic app-route denial (grants/routes change it).
        "permission_denied" -> if (!text.startsWith("Permission denied", true) &&
            !text.startsWith("Access denied", true) &&
            !text.startsWith("Access was denied", true)) null else
            "Recovery, now in this turn: the current route/UID cannot access this; repeating the identical call " +
                "cannot succeed. Do not retry unchanged and do not defer this to a later turn. Use an authorized " +
                "route that already exists: request_storage_access for shared-storage paths, copy_protected_file " +
                "for another app's private data, or shell with the access level the user has already allowed. " +
                "If no authorized route exists, say exactly which access is missing instead of retrying."
        // Transient text alone never arms the breaker; structured
        // timeout/connect/ssl/io/shell_exit identical calls do.
        "timeout", "dns", "connect", "ssl", "io", "shell_exit" ->
            if (result.error == null) null else
            "Recovery, now in this turn: this exact call failed deterministically as far as " +
                "repeating it unchanged can tell. Change the arguments, target, or state, or use a " +
                "different tool; do not retry unchanged and do not defer this to a later turn."
        // Plain text tool_error stays unhinted (shell output can mention
        // anything); structured tool_error arms the identical-call breaker.
        "tool_error" -> if (result.error == null) null else
            "Recovery, now in this turn: change the arguments, target, or state, or use a " +
                "different tool; do not retry unchanged and do not defer this to a later turn."
        else -> null
    }
}

/**
 * Append the recovery hint to a deterministic failure the first time it
 * happens, not only when the loop breaker finally blocks the third
 * identical call. Idempotent: a result already carrying the hint (or
 * the breaker text) is returned unchanged. Record the failure loop on
 * the original result before applying this, so hint wording can never
 * change the error class.
 */
internal fun withRecoveryHint(result: ToolResult): ToolResult {
    if (result.ok) return result
    val hint = deterministicToolFailureHint(result) ?: return result
    if (result.output.contains(hint)) return result
    return result.copy(output = result.output.trimEnd() + "\n" + hint)
}

private val PATH_ERROR_CLASSES = setOf(
    "not_found", "not_a_file", "not_a_directory", "protected_path",
    "image_text_read", "binary_text_read", "unsupported_image",
)

/**
 * Same tool, same canonical args, same deterministic error: two real
 * executions maximum, third blocked. A different error resets that call's
 * count. Any state-changing call clears the tracker, because a retry after
 * state changes is legitimate. Signatures stay in memory only.
 */
internal class DeterministicToolFailureLoop {
    data class State(
        val count: Int,
        val errorClass: String,
        val hint: String,
        val blockedAttempts: Int = 0,
        /** Path the failure named, when it named one. Scopes state-change
         *  invalidation to failures the change could actually fix. */
        val targetPath: String? = null,
    ) {
        val blockedCount: Int get() = blockedAttempts
    }
    private val lock = Any()
    private val states = mutableMapOf<String, State>()

    fun blocked(signature: String): State? = synchronized(lock) {
        states[signature]?.takeIf { it.count >= 2 }
    }

    /**
     * Like [blocked], but counts each blocked retry so the breaker can
     * escalate. On device the breaker fired three times and the model
     * still retried the identical call; an unchanged message invites an
     * unchanged retry.
     */
    fun blockedAttempt(signature: String): State? = synchronized(lock) {
        val state = states[signature]?.takeIf { it.count >= 2 } ?: return null
        val next = state.copy(blockedAttempts = state.blockedAttempts + 1)
        states[signature] = next
        next
    }

    /** Alias: count an ignored breaker (see [blockedAttempt]). */
    fun noteBlocked(signature: String): State? = blockedAttempt(signature)

    fun record(signature: String, result: ToolResult): State? {
        val hint = deterministicToolFailureHint(result)
        val errorClass = toolErrorClass(result)
        if (hint == null || errorClass == null) {
            // Transient/different outcome resets the consecutive streak
            // instead of resuming an old count.
            clear(signature)
            return null
        }
        // Only path failures carry a target: namedPath would otherwise
        // read "Unknown tool: frobnicate" as a path and scope its
        // invalidation to changes mentioning the tool name.
        val target = if (errorClass in PATH_ERROR_CLASSES) namedPath(result) else null
        return synchronized(lock) {
            val previous = states[signature]
            val next = if (previous?.errorClass == errorClass)
                previous.copy(count = previous.count + 1, hint = hint,
                    targetPath = target ?: previous.targetPath)
            else State(1, errorClass, hint, targetPath = target)
            states[signature] = next
            next
        }
    }

    fun clear(signature: String) = synchronized(lock) { states.remove(signature) }
    fun invalidate() = synchronized(lock) { states.clear() }

    /**
     * A successful state-changing call ran. Clear only failures it could
     * plausibly fix: non-path failures (a plugin install can fix an
     * unknown tool) and path failures whose target, parent, or file name
     * the change mentions (write_file/file_restore/create_dir/shell on
     * that path). An unrelated mutation must not reset the breaker:
     * on device a root shell inspecting an unrelated backup between
     * file_info(pass-diag/counts.py) repeats wiped the count, so the
     * identical missing-file call executed a third time before blocking.
     */
    fun noteStateChange(changedText: String) = synchronized(lock) {
        val changed = changedText.replace('\\', '/')
        states.entries.removeIf { (_, state) ->
            val target = state.targetPath?.replace('\\', '/') ?: return@removeIf true
            val parent = parentOf(target)
            target in changed || baseOf(target) in changed ||
                (parent != "." && parent in changed)
        }
    }
    fun count(signature: String): Int = synchronized(lock) { states[signature]?.count ?: 0 }

    companion object {
        fun blockedResult(toolName: String, state: State): ToolResult = ToolResult(
            false,
            // Count clamped at the blocking threshold: parallel
            // identical calls can record past 2 before the block
            // lands, and a rising count would make each refusal in
            // history different bytes. Frozen text stays identical.
            "Loop breaker: this exact $toolName call already failed ${minOf(state.count, 2)} times " +
                "(${plainErrorClass(state.errorClass)}), so it was not run again. ${state.hint} " +
                "Change the tool, arguments, or state before retrying. " +
                "Act on the recovery step now, in this turn: do not defer it to the next turn, " +
                "do not end the turn reporting this failure, and do not ask the user to fix what a tool call can fix." +
                when {
                    state.blockedAttempts >= 3 ->
                        " HARD STOP: you have ignored this breaker ${state.blockedAttempts} times. " +
                            "Ignored breakers count toward the run budget and the run pauses. " +
                            "Your next action must be a different tool, different arguments, or a final answer."
                    state.blockedAttempts >= 2 ->
                        " STOP: this is blocked attempt ${state.blockedAttempts} for the identical call. " +
                            "Your next tool call must be the recovery step above (a different tool, corrected " +
                            "arguments, or a state change) — not this call again."
                    else -> ""
                },
        )

        /** Human label for an internal error class; raw codes never surface. */
        internal fun plainErrorClass(errorClass: String): String = when (errorClass) {
            "not_found" -> "the target does not exist"
            "not_a_file" -> "the path is not a file"
            "not_a_directory" -> "the path is not a directory"
            "missing_argument" -> "a required argument was missing"
            "invalid_arguments" -> "the arguments were invalid"
            "unknown_tool" -> "the tool name was unknown"
            "subagent_unavailable" -> "the tool is unavailable to subagents"
            "protected_path" -> "the path is protected"
            "user_denied" -> "the user denied it"
            "unsupported_image" -> "the image format is unsupported"
            "image_text_read" -> "an image was read as text"
            "binary_text_read" -> "a binary file was read as text"
            "permission_denied" -> "permission was denied"
            "timeout" -> "it timed out"
            "dns" -> "the host name did not resolve"
            else -> "the same failure each time"
        }
    }
}

/** True when [result] is the deterministic loop breaker refusing a repeat. */
internal fun isLoopBreakerResult(result: ToolResult): Boolean =
    !result.ok && toolErrorClass(result) == "loop_breaker"

/**
 * Parent-facing notice for a subagent loop breaker. The subagent keeps
 * running with a changed approach; the parent is told via its step feed
 * and the final task result, never by killing the whole parent run.
 */
internal fun loopBreakerParentNote(toolName: String): String =
    "Loop breaker in subagent: $toolName blocked after repeated deterministic " +
        "failure; parent notified, subagent continues with a changed approach."

/**
 * Loop-guard STOP inside a subagent ends only the subagent. The parent
 * gets a failed task result it can act on and its run continues; this
 * must never become AgentEvent.Finished for the parent turn.
 */
internal fun subagentLoopStopResult(note: String, loopNotes: List<String> = emptyList()): ToolResult =
    ToolResult(
        false,
        "Subagent stopped by loop guard after repeated no-progress rounds. " +
            note.trim() + " Do the remaining work yourself or delegate a narrower task. " +
            "The parent run continues." +
            if (loopNotes.isEmpty()) "" else
                "\n\n[Subagent loop-breaker notes for parent: " + loopNotes.joinToString(" ") + "]",
    )

/** Append loop-breaker notes to a subagent's final answer for the parent model. */
internal fun withLoopBreakerNotes(output: String, loopNotes: List<String>): String =
    if (loopNotes.isEmpty()) output else
        output + "\n\n[Subagent loop-breaker notes for parent: " + loopNotes.joinToString(" ") + "]"

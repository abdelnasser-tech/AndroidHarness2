package com.androidharness.app.agent

import com.androidharness.app.tools.ToolError
import com.androidharness.app.tools.ToolErrorCodes
import com.androidharness.app.tools.ToolResult
import com.androidharness.app.tools.ToolRetryability
import com.androidharness.app.tools.normalizedToolErrorCode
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
    // Normalized, so producer spelling drift cannot split one class,
    // and a blank code is the generic class, not an escape hatch.
    result.error?.let { return normalizedToolErrorCode(it.code) }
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
    // Structured target wins: a prepended hint/label moves the path off
    // the first line, which used to un-scope state-change invalidation.
    result.error?.targetPath?.trim()?.takeIf { it.isNotEmpty() && it.length <= 300 }
        ?.let { return it }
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
    val errorClass = toolErrorClass(result)
    // Memory optimistic-concurrency guard (surfaced Dec 30-31, 2026
    // three times, relayed by the user each time): name the exact
    // same-turn recovery instead of the generic deterministic hint.
    if ("previous_text is missing" in text || "Memory changed or previous_text" in text) {
        return "Recovery, now in this turn: recall the exact memory you were updating, " +
            "copy its current text verbatim into previous_text, and retry the remember " +
            "update once with the same memory_id. Do not create a duplicate memory and " +
            "do not defer this to a later turn. Report saved, or still failing with the " +
            "exact error."
    }
    return when (errorClass) {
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
        // Custom structured code over recognized producer text (a
        // workspace-route refusal saying "Path does not exist: x"):
        // keep the hint the bare text always carried, so attaching a
        // typed code never removes guidance or changes first-failure
        // bytes. The class streak still keys off the structured code.
        else -> if (result.error == null) null
            else deterministicToolFailureHint(result.copy(error = null))
    }
}

/**
 * Hint the breaker stores and repeats when it blocks. Wider than
 * [deterministicToolFailureHint]: any structured failure arms the
 * breaker, including custom codes and known codes whose text anchor a
 * prepended label broke (permission_denied behind "Could not click…"
 * used to record nothing and retry forever). Deliberately NOT what
 * [withRecoveryHint] appends, so first-failure history bytes for those
 * results stay exactly as the producer wrote them; the generic step
 * only surfaces in the blocked refusal, which is new bytes either way.
 * Plain-text failures keep the old rule: no deterministic hint, no arm,
 * so shell stderr mentioning anything cannot impersonate a class.
 */
internal fun breakerHint(result: ToolResult): String? {
    deterministicToolFailureHint(result)?.let { return it }
    val error = result.error ?: return null
    val next = error.nextAction?.trim()?.takeIf { it.isNotEmpty() }
    return "Recovery, now in this turn: " +
        (next?.let { "next step: $it. " } ?: "") +
        "Change the arguments, target, or state, or use a different tool; " +
        "do not retry unchanged and do not defer this to a later turn."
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

/** Classes that never class-block: the next call cannot be judged
 * before it runs (a new tool name may be valid, a different command
 * may be approved), so only the identical call is breaker-bound. */
private val NO_CLASS_BLOCK = setOf(
    ToolErrorCodes.UNKNOWN_TOOL, "subagent_unavailable",
    ToolErrorCodes.USER_DENIED, ToolErrorCodes.LOOP_BREAKER,
)

private val PATH_ARG_KEYS = listOf(
    "path", "file_path", "filePath", "dir", "directory", "cwd", "source", "destination",
)

/** Same target however spelled: ./a//b/ and a/b are one failure. */
private fun normalizedTarget(path: String): String {
    var normalized = path.trim().replace('\\', '/').replace(Regex("/+"), "/")
    while (normalized.startsWith("./")) normalized = normalized.removePrefix("./")
    if (normalized.length > 1) normalized = normalized.trimEnd('/')
    return normalized
}

private fun toolOfSignature(signature: String): String =
    signature.substringBefore(':').takeIf { it.isNotBlank() } ?: signature

/** Path-like argument values in a canonical signature, normalized. */
private fun signatureTargets(signature: String): Set<String> {
    val args = signature.substringAfter(':', "")
    val obj = runCatching { Json.parseToJsonElement(args) as? JsonObject }.getOrNull()
        ?: return emptySet()
    return PATH_ARG_KEYS.mapNotNull { key ->
        (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }.map(::normalizedTarget).filter { it.isNotEmpty() }.toSet()
}

/**
 * Anti-thrash for repeated failures, two scopes:
 *
 * Exact: same tool, same canonical args, same error. Two real
 * executions maximum, third blocked; a typed NEVER (or a user denial)
 * blocks the second attempt, because one execution already proved the
 * identical call cannot succeed and re-asking/re-running is pure cost.
 * A different error resets that call's count.
 *
 * Class: structured failures only, varied arguments. At most two
 * retries per failure class (three failures total) with no intervening
 * success, then the next matching call is blocked before it runs.
 * Matching is tool+class, except path failures, which match on
 * class+normalized target across tools (read_file/file_info/grep on
 * the same missing path is one thrash; a different path is a corrected
 * call and stays allowed). Any successful tool result resets class
 * streaks: the recovery step (list_dir, tool_search, a state change)
 * succeeding is exactly the progress that re-arms the tool, while the
 * exact-call state survives it, so interleaving a trivial success
 * cannot launder an identical repeat. A successful state change also
 * clears exact states it could plausibly fix (see [noteStateChange]).
 * Signatures and streaks stay in memory only; nothing here is written
 * into model-visible history except the blocked refusal itself.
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
        /** Executions allowed before blocking: 1 for NEVER, 2 exact,
         *  3 class (initial attempt plus at most two retries). */
        val threshold: Int = 2,
        /** True when this state is a varied-arguments class streak. */
        val classScope: Boolean = false,
        val retryable: ToolRetryability = ToolRetryability.UNKNOWN,
        val nextAction: String? = null,
        /** Normalized failure text fingerprint; same command with a new
         *  failure signature is a new streak, not a repeat. */
        val failureSignature: String = "",
        /** Record order, to pick the freshest matching class streak. */
        val sequence: Long = 0,
    ) {
        val blockedCount: Int get() = blockedAttempts
        val armed: Boolean get() = count >= threshold
    }
    private val lock = Any()
    private val states = mutableMapOf<String, State>()
    private val classStates = mutableMapOf<String, State>()
    private var sequence = 0L
    private var globalFailures = 0
    private var lastFailureTool: String? = null

    /** Exact state if armed, else an armed class streak this call matches. */
    private fun matchingLocked(signature: String): Pair<String, State>? {
        states[signature]?.takeIf { it.armed }?.let { return signature to it }
        val tool = toolOfSignature(signature)
        val targets = signatureTargets(signature)
        return classStates.entries
            .filter { (key, state) ->
                state.armed && when {
                    key.startsWith("tool:") -> key == "tool:$tool:${state.errorClass}"
                    key.startsWith("path:") -> state.targetPath != null &&
                        normalizedTarget(state.targetPath) in targets
                    else -> false
                }
            }
            .maxByOrNull { it.value.sequence }
            ?.let { it.key to it.value }
    }

    fun blocked(signature: String): State? = synchronized(lock) {
        matchingLocked(signature)?.second
    }

    /**
     * Like [blocked], but counts each blocked retry so the breaker can
     * escalate. On device the breaker fired three times and the model
     * still retried the identical call; an unchanged message invites an
     * unchanged retry.
     */
    fun blockedAttempt(signature: String, allowReadOnlyRecovery: Boolean = false): State? = synchronized(lock) {
        val (key, state) = matchingLocked(signature) ?: run {
            if (globalFailures < MAX_GLOBAL_FAILURES) return null
            val tool = toolOfSignature(signature)
            val global = State(
                count = globalFailures, errorClass = "global_retry_cap",
                hint = "Global retry cap reached after $MAX_GLOBAL_FAILURES deterministic failures. " +
                    "Use a read-only recovery step or a different tool before retrying.",
                threshold = MAX_GLOBAL_FAILURES, classScope = true,
                retryable = ToolRetryability.AFTER_CHANGE,
                nextAction = "use a read-only recovery step or a different tool",
            )
            if (allowReadOnlyRecovery) return null
            classStates["tool:$tool:global_retry_cap"] = global
            return global
        }
        // A different read-only call is the recovery path, not a retry.
        // The identical exact call remains blocked.
        if (allowReadOnlyRecovery && state.classScope) return null
        val next = state.copy(blockedAttempts = state.blockedAttempts + 1)
        if (state.classScope) classStates[key] = next else states[key] = next
        next
    }

    /** Alias: count an ignored breaker (see [blockedAttempt]). */
    fun noteBlocked(signature: String): State? = blockedAttempt(signature)

    fun record(signature: String, result: ToolResult): State? {
        if (result.ok) {
            synchronized(lock) {
                val successTool = toolOfSignature(signature)
                val armedOtherTool = states.any { (sig, state) ->
                    state.armed && toolOfSignature(sig) != successTool
                } || classStates.values.any { it.armed } ||
                    globalFailures >= MAX_GLOBAL_FAILURES ||
                    (globalFailures > 0 && lastFailureTool != null && lastFailureTool != successTool)
                states.remove(signature)
                classStates.clear()
                if (armedOtherTool) {
                    // Successful different-tool recovery resets the armed
                    // breaker and its bounded global retry counter.
                    states.entries.removeIf { (sig, state) ->
                        state.armed && toolOfSignature(sig) != successTool
                    }
                    globalFailures = 0
                    lastFailureTool = null
                }
            }
            return null
        }
        val errorClass = toolErrorClass(result) ?: return null
        if (errorClass == ToolErrorCodes.LOOP_BREAKER) {
            // A refusal fed back through record must not reset the
            // streak it is enforcing, nor count as a fresh failure.
            return null
        }
        val hint = breakerHint(result)
        if (hint == null) {
            // Plain-text transient/unknown outcome resets the exact
            // consecutive streak instead of resuming an old count.
            // Class streaks survive: it was not progress.
            clear(signature)
            return null
        }
        // Only path failures carry a target: namedPath would otherwise
        // read "Unknown tool: frobnicate" as a path and scope its
        // invalidation to changes mentioning the tool name.
        val target = if (errorClass in PATH_ERROR_CLASSES) namedPath(result) else null
        val retryable = result.error?.retryable
            ?: if (errorClass == ToolErrorCodes.USER_DENIED) ToolRetryability.NEVER
                else ToolRetryability.AFTER_CHANGE
        val nextAction = result.error?.nextAction?.trim()?.takeIf { it.isNotEmpty() }
        val threshold = if (retryable == ToolRetryability.NEVER) 1 else 2
        val failureSignature = failureSignature(result)
        return synchronized(lock) {
            globalFailures++
            lastFailureTool = toolOfSignature(signature)
            val order = ++sequence
            val previous = states[signature]
            val next = if (previous?.errorClass == errorClass &&
                previous.failureSignature == failureSignature)
                previous.copy(count = previous.count + 1, hint = hint,
                    targetPath = target ?: previous.targetPath,
                    threshold = threshold, retryable = retryable,
                    nextAction = nextAction ?: previous.nextAction, sequence = order)
            else State(1, errorClass, hint, targetPath = target,
                threshold = threshold, retryable = retryable,
                nextAction = nextAction, sequence = order,
                failureSignature = failureSignature)
            states[signature] = next
            // Class streak: structured failures only. Plain text can
            // be shell stderr impersonating a class; a typed code is
            // the producer asserting the class.
            if (result.error != null && errorClass !in NO_CLASS_BLOCK) {
                val key = if (errorClass in PATH_ERROR_CLASSES && target != null)
                    "path:$errorClass:${normalizedTarget(target)}"
                else "tool:${toolOfSignature(signature)}:$errorClass"
                val priorClass = classStates[key]
                val classTarget = target?.let(::normalizedTarget)
                classStates[key] = if (priorClass != null)
                    priorClass.copy(count = priorClass.count + 1, hint = hint,
                        targetPath = classTarget ?: priorClass.targetPath,
                        retryable = retryable,
                        nextAction = nextAction ?: priorClass.nextAction,
                        sequence = order)
                else State(1, errorClass, hint, targetPath = classTarget,
                    threshold = 3, classScope = true, retryable = retryable,
                    nextAction = nextAction, sequence = order)
            }
            next
        }
    }

    fun clear(signature: String) = synchronized(lock) { states.remove(signature) }
    fun invalidate() = synchronized(lock) {
        states.clear(); classStates.clear(); globalFailures = 0; lastFailureTool = null
    }

    internal fun globalFailureCount(): Int = synchronized(lock) { globalFailures }

    private fun failureSignature(result: ToolResult): String {
        val normalized = result.output.lineSequence().take(3).joinToString(" ")
            .lowercase().replace(Regex("[0-9]+"), "#")
            .replace(Regex("\\s+"), " ").trim().take(200)
        return (result.error?.code ?: "") + "|" + normalized.hashCode().toString(16)
    }

    /**
     * A successful state-changing call ran. Clear only failures it could
     * plausibly fix: non-path failures (a plugin install can fix an
     * unknown tool) and path failures whose target, parent, or file name
     * the change mentions (write_file/file_restore/create_dir/shell on
     * that path). An unrelated mutation must not reset the breaker:
     * on device a root shell inspecting an unrelated backup between
     * file_info(pass-diag/counts.py) repeats wiped the count, so the
     * identical missing-file call executed a third time before blocking.
     * Class streaks follow the same scoping.
     */
    fun noteStateChange(changedText: String) = synchronized(lock) {
        val changed = changedText.replace('\\', '/')
        // Path-segment match, not substring: a one-letter parent ("a")
        // is a substring of almost any command text, which used to
        // wipe the breaker on unrelated mutations.
        fun mentions(needle: String): Boolean =
            Regex("(?<![A-Za-z0-9_.-])" + Regex.escape(needle) + "(?![A-Za-z0-9_.-])")
                .containsMatchIn(changed)
        fun fixable(state: State): Boolean {
            val target = state.targetPath?.replace('\\', '/') ?: return true
            val parent = parentOf(target)
            return mentions(target) || mentions(baseOf(target)) ||
                (parent != "." && mentions(parent))
        }
        states.entries.removeIf { (_, state) -> fixable(state) }
        classStates.entries.removeIf { (_, state) -> fixable(state) }
    }
    fun count(signature: String): Int = synchronized(lock) { states[signature]?.count ?: 0 }

    companion object {
        const val MAX_GLOBAL_FAILURES = 12

        fun blockedResult(toolName: String, state: State): ToolResult = ToolResult(
            false,
            // Count clamped at the blocking threshold: parallel
            // identical calls can record past it before the block
            // lands, and a rising count would make each refusal in
            // history different bytes. Frozen text stays identical
            // across repeat refusals (escalation suffix aside, which
            // is the pre-existing ignored-breaker signal).
            (if (state.classScope) {
                val subject = state.targetPath?.let { "calls for $it" } ?: "$toolName calls"
                "Loop breaker: $subject already failed ${minOf(state.count, if (state.errorClass == "global_retry_cap") MAX_GLOBAL_FAILURES else 3)} times " +
                    "with the same failure (${plainErrorClass(state.errorClass)}), " +
                    "so this $toolName call was not run. ${state.hint} " +
                    "A successful recovery step with a different tool, or a state change, " +
                    "re-arms it; changing only the arguments does not. "
            } else {
                val times = minOf(state.count, state.threshold)
                "Loop breaker: this exact $toolName call already failed $times " +
                    "${if (times == 1) "time" else "times"} " +
                    "(${plainErrorClass(state.errorClass)}), so it was not run again. ${state.hint} " +
                    "Change the tool, arguments, or state before retrying. "
            }) +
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
            error = ToolError(
                ToolErrorCodes.LOOP_BREAKER, ToolRetryability.NEVER,
                state.nextAction ?: "change the tool, arguments, or state before retrying",
                state.targetPath,
            ),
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
            "global_retry_cap" -> "the global retry cap was reached"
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

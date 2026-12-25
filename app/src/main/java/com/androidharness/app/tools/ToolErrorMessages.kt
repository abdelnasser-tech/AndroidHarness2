package com.androidharness.app.tools

import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Plain cause + next step for tool failures.
 *
 * Tool errors are model-facing (and shown in the transcript), so they
 * stay in canonical English: failure classification keys off these
 * phrases, and translating them would break the loop breaker. What
 * they must never carry is a raw exception class name, errno, or
 * internal error code with no explanation — "not_found" alone tells
 * neither the model nor the user what to do next.
 *
 * Curated [ToolFailure] messages pass through (they already name the
 * cause); the common terse shapes gain an explicit next step here so
 * every tool benefits without editing each throw site. Anything else
 * is mapped by exception type, with the original detail kept only
 * after stripping class-name/code prefixes.
 */
internal fun plainToolError(toolName: String, e: Throwable): String {
    if (e is ToolFailure) {
        val message = e.message?.takeIf { it.isNotBlank() }
            ?: return "$toolName could not run. Next: check the arguments and try a different approach."
        return withNextStep(message)
    }
    val detail = sanitizedDetail(e)
    return when (e) {
        is FileNotFoundException ->
            "That file or folder does not exist${detail?.let { ": $it" } ?: ""}. " +
                "Next: verify the path (list the parent folder) or create the missing item first. Do not retry unchanged."
        is UnknownHostException ->
            "Could not reach that host: its name did not resolve (DNS). " +
                "Next: check the address for typos and that the device is online; do not retry unchanged."
        is SocketTimeoutException, is InterruptedIOException ->
            "$toolName timed out waiting for a response. " +
                "Next: retry once with a smaller request, or check whether the service is up; do not loop on it."
        is ConnectException ->
            "Could not connect: the other end refused or is unreachable. " +
                "Next: check the address/port and that the service is running; do not retry unchanged."
        is SSLException ->
            "The secure connection failed (certificate or TLS problem). " +
                "Next: verify the address is the real service; do not bypass certificate checks."
        is SecurityException ->
            "Permission denied for $toolName${detail?.let { ": $it" } ?: ""}. " +
                "Next: use a path or route the app is allowed to access, or ask the user to grant access."
        is NumberFormatException, is IllegalArgumentException ->
            "Invalid argument for $toolName${detail?.let { ": $it" } ?: ""}. " +
                "Next: fix the argument values to match the tool schema before retrying."
        is IOException ->
            "$toolName hit a read/write problem${detail?.let { ": $it" } ?: ""}. " +
                "Next: check the path, free space, and that nothing else is using the file; do not retry unchanged."
        else ->
            "$toolName failed unexpectedly${detail?.let { ": $it" } ?: ""}. " +
                "Next: change the arguments or use a different tool; do not retry unchanged."
    }
}

/** Append the next step to the terse curated shapes that lack one. */
internal fun withNextStep(message: String): String {
    val lower = message.lowercase()
    val hasNextStep = listOf("next:", "use ", "try ", "check ", "verify ", "provide ",
        "choose ", "fix ", "pass ", "switch ", "turn ", "ask ", "do not retry",
        "create ", "list ", "omit", "or use", "instead")
        .any { it in lower }
    if (hasNextStep) return message
    val base = if (message.endsWith(".")) message else "$message."
    return when {
        lower.startsWith("missing required argument:") ->
            "$base Next: resend the call with that argument filled in."
        "does not exist" in lower ->
            "$base Next: verify the path (list the parent folder) or create the missing item first. Do not retry unchanged."
        lower.startsWith("not a file:") ->
            "$base Next: choose a file path, or list the directory first. Do not retry unchanged."
        lower.startsWith("not a directory:") ->
            "$base Next: choose a directory path, or list its parent first. Do not retry unchanged."
        else -> message
    }
}

/**
 * Original detail with raw-code dressing stripped: leading exception
 * class names, errno/code fields, and stack fragments never reach
 * the model or transcript. Returns null when nothing human remains.
 */
internal fun sanitizedDetail(e: Throwable): String? {
    var text = e.message?.trim()?.takeIf { it.isNotBlank() } ?: return null
    // "java.io.IOException: real message" / "android.system.ErrnoException: ..."
    text = text.replace(Regex("""^[\w.$]+(?:Exception|Error):\s*"""), "")
    // "open failed: EACCES (Permission denied)" -> keep the plain part.
    text = text.replace(Regex("""\bE[A-Z]{3,}\b\s*"""), "")
    text = text.replace(Regex("""\b(?:errno|code|errorCode)\s*[=:]\s*-?\d+\b,?\s*""", RegexOption.IGNORE_CASE), "")
    text = text.lineSequence().firstOrNull()?.trim()?.trim('(', ')', ':', ',')?.trim().orEmpty()
    if (text.length > 240) text = text.take(240).trimEnd() + "…"
    return text.takeIf { it.isNotBlank() && it.any { c -> c.isLetter() } }
}

/** Structured twin of [plainToolError]: same model-facing text, plus a
 * machine-readable code so classification survives prepended hints,
 * route labels, and producer wording drift. */
internal fun structuredToolError(e: Throwable): ToolError = when (e) {
    is ToolFailure -> ToolError(
        e.code ?: when {
            e.message?.startsWith("Missing required argument:", true) == true -> "missing_argument"
            e.message?.contains("does not exist", true) == true -> "not_found"
            e.message?.startsWith("Unknown tool:", true) == true -> "unknown_tool"
            else -> "tool_error"
        }, e.retryable, e.nextAction, e.targetPath)
    is FileNotFoundException -> ToolError("not_found", ToolRetryability.AFTER_CHANGE,
        "verify the path or create the missing item first")
    is UnknownHostException -> ToolError("dns", ToolRetryability.AFTER_CHANGE,
        "check the address and that the device is online")
    is SocketTimeoutException, is InterruptedIOException ->
        ToolError("timeout", ToolRetryability.TRANSIENT, "retry once smaller or check the service")
    is ConnectException -> ToolError("connect", ToolRetryability.AFTER_CHANGE,
        "check the address/port and that the service is running")
    is SSLException -> ToolError("ssl", ToolRetryability.NEVER,
        "verify the address is the real service; do not bypass certificate checks")
    is SecurityException -> ToolError("permission_denied", ToolRetryability.AFTER_CHANGE,
        "use an allowed path or route, or ask the user to grant access")
    is NumberFormatException, is IllegalArgumentException ->
        ToolError("invalid_arguments", ToolRetryability.AFTER_CHANGE, "fix the argument values")
    is IOException -> ToolError("io", ToolRetryability.AFTER_CHANGE,
        "check the path, free space, and that nothing else is using the file")
    else -> ToolError("tool_error", ToolRetryability.UNKNOWN, "change arguments or use a different tool")
}

internal fun plainToolErrorResult(toolName: String, e: Throwable): ToolResult =
    ToolResult(false, plainToolError(toolName, e), error = structuredToolError(e))

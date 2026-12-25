package com.androidharness.app.tools

import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketException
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

/** Default retryability + next action per canonical code, used when a
 * producer named the code but left the typed fields unset. Explicit
 * producer values always win. */
internal fun toolErrorDefaults(code: String): Pair<ToolRetryability, String> = when (code) {
    ToolErrorCodes.NOT_FOUND ->
        ToolRetryability.AFTER_CHANGE to "verify the path or create the missing item first"
    ToolErrorCodes.NOT_A_FILE ->
        ToolRetryability.AFTER_CHANGE to "choose a file path, or list the directory first"
    ToolErrorCodes.NOT_A_DIRECTORY ->
        ToolRetryability.AFTER_CHANGE to "choose a directory path, or list its parent first"
    ToolErrorCodes.MISSING_ARGUMENT ->
        ToolRetryability.AFTER_CHANGE to "resend the call with the missing argument filled in"
    ToolErrorCodes.INVALID_ARGUMENTS ->
        ToolRetryability.AFTER_CHANGE to "fix the argument values to match the tool schema"
    ToolErrorCodes.UNKNOWN_TOOL ->
        ToolRetryability.AFTER_CHANGE to "pick the exact name from the available tools, or call tool_search"
    ToolErrorCodes.PERMISSION_DENIED ->
        ToolRetryability.AFTER_CHANGE to "use an allowed path or route, or ask the user to grant access"
    ToolErrorCodes.PROTECTED_PATH ->
        ToolRetryability.AFTER_CHANGE to "copy it into the workspace through the authorized route"
    ToolErrorCodes.USER_DENIED, ToolErrorCodes.SSL ->
        ToolRetryability.NEVER to "do not retry this call or route around it"
    ToolErrorCodes.TIMEOUT ->
        ToolRetryability.TRANSIENT to "retry once smaller or check the service"
    ToolErrorCodes.DNS ->
        ToolRetryability.AFTER_CHANGE to "check the address and that the device is online"
    ToolErrorCodes.CONNECT ->
        ToolRetryability.AFTER_CHANGE to "check the address/port and that the service is running"
    ToolErrorCodes.IO ->
        ToolRetryability.AFTER_CHANGE to "check the path, free space, and that nothing else is using the file"
    ToolErrorCodes.SHELL_EXIT ->
        ToolRetryability.AFTER_CHANGE to "change the command, arguments, or state before retrying"
    ToolErrorCodes.LOOP_BREAKER ->
        ToolRetryability.NEVER to "change the tool, arguments, or state before retrying"
    else -> ToolRetryability.UNKNOWN to "change arguments or use a different tool"
}

/** Fill unset typed fields from the code's defaults and canonicalize. */
internal fun ToolError.withDefaults(): ToolError {
    val normalized = normalized()
    val (retryable, nextAction) = toolErrorDefaults(normalized.code)
    return normalized.copy(
        retryable = if (normalized.retryable == ToolRetryability.UNKNOWN) retryable
            else normalized.retryable,
        nextAction = normalized.nextAction ?: nextAction,
    )
}

/** Path named after the colon of an anchored path-failure message. */
private fun pathAfterColon(message: String?): String? {
    val path = message?.substringAfter(": ", "")?.trim()?.trim('"')
        ?.lineSequence()?.firstOrNull()?.trim().orEmpty()
    return path.takeIf { it.isNotEmpty() && it.length <= 300 && !it.contains(' ') }
}

/**
 * Code inferred from a curated [ToolFailure] message. Anchored to the
 * producer shapes (the same anchors text classification uses), so a
 * structured code never disagrees with the class the bare text would
 * have had: before this, "Not a file: x" thrown as a ToolFailure was
 * stamped tool_error and lost its specific recovery hint.
 */
private fun inferredToolFailureCode(message: String?): String {
    val text = message?.trimStart().orEmpty()
    return when {
        text.startsWith("Missing required argument:", true) -> ToolErrorCodes.MISSING_ARGUMENT
        text.startsWith("Invalid tool arguments:", true) ||
            text.startsWith("Invalid glob pattern:", true) -> ToolErrorCodes.INVALID_ARGUMENTS
        text.startsWith("Unknown tool:", true) -> ToolErrorCodes.UNKNOWN_TOOL
        text.startsWith("Protected path", true) -> ToolErrorCodes.PROTECTED_PATH
        text.startsWith("The user denied permission", true) -> ToolErrorCodes.USER_DENIED
        text.startsWith("Image file, not text:", true) -> "image_text_read"
        text.startsWith("Binary file, not text:", true) -> "binary_text_read"
        text.startsWith("Unsupported image format:", true) -> "unsupported_image"
        text.startsWith("Not a file:", true) -> ToolErrorCodes.NOT_A_FILE
        text.startsWith("Not a directory:", true) -> ToolErrorCodes.NOT_A_DIRECTORY
        text.startsWith("Permission denied", true) ||
            text.startsWith("Access denied", true) ||
            text.startsWith("Access was denied", true) -> ToolErrorCodes.PERMISSION_DENIED
        text.contains("is not available to subagents", true) ||
            text.contains("is not available to a read-only subagent", true) -> "subagent_unavailable"
        // Curated producer text, not shell stderr: the contains form is
        // the long-standing ToolFailure shape ("File X does not exist").
        text.contains("does not exist", true) -> ToolErrorCodes.NOT_FOUND
        else -> ToolErrorCodes.TOOL_ERROR
    }
}

private val PATH_ERROR_CODES = setOf(
    ToolErrorCodes.NOT_FOUND, ToolErrorCodes.NOT_A_FILE, ToolErrorCodes.NOT_A_DIRECTORY,
    ToolErrorCodes.PROTECTED_PATH, "image_text_read", "binary_text_read", "unsupported_image",
)

/** Structured twin of [plainToolError]: same model-facing text, plus a
 * machine-readable code so classification survives prepended hints,
 * route labels, and producer wording drift. */
internal fun structuredToolError(e: Throwable): ToolError = when (e) {
    is ToolFailure -> {
        val code = e.code?.takeIf { it.isNotBlank() }?.let(::normalizedToolErrorCode)
            ?: inferredToolFailureCode(e.message)
        ToolError(
            code, e.retryable, e.nextAction,
            e.targetPath ?: if (code in PATH_ERROR_CODES) pathAfterColon(e.message) else null,
        ).withDefaults()
    }
    is FileNotFoundException -> ToolError(ToolErrorCodes.NOT_FOUND, ToolRetryability.AFTER_CHANGE,
        "verify the path or create the missing item first",
        targetPath = e.message?.trim()?.substringBefore(" (")?.takeIf {
            it.isNotEmpty() && it.length <= 300 && !it.contains(' ')
        })
    is UnknownHostException -> ToolError(ToolErrorCodes.DNS, ToolRetryability.AFTER_CHANGE,
        "check the address and that the device is online")
    is SocketTimeoutException, is InterruptedIOException ->
        ToolError(ToolErrorCodes.TIMEOUT, ToolRetryability.TRANSIENT, "retry once smaller or check the service")
    is ConnectException, is SocketException -> ToolError(ToolErrorCodes.CONNECT, ToolRetryability.AFTER_CHANGE,
        "check the address/port and that the service is running")
    is SSLException -> ToolError(ToolErrorCodes.SSL, ToolRetryability.NEVER,
        "verify the address is the real service; do not bypass certificate checks")
    is SecurityException -> ToolError(ToolErrorCodes.PERMISSION_DENIED, ToolRetryability.AFTER_CHANGE,
        "use an allowed path or route, or ask the user to grant access")
    is NumberFormatException, is IllegalArgumentException ->
        ToolError(ToolErrorCodes.INVALID_ARGUMENTS, ToolRetryability.AFTER_CHANGE, "fix the argument values")
    is IOException -> ToolError(ToolErrorCodes.IO, ToolRetryability.AFTER_CHANGE,
        "check the path, free space, and that nothing else is using the file")
    else -> ToolError(ToolErrorCodes.TOOL_ERROR, ToolRetryability.UNKNOWN, "change arguments or use a different tool")
}

internal fun plainToolErrorResult(toolName: String, e: Throwable): ToolResult =
    ToolResult(false, plainToolError(toolName, e), error = structuredToolError(e))
